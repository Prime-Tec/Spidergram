/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

/** Interface texts of the Spidergram additions (Russian; the app's own strings stay translated). */
final class SpiderStrings {

    private SpiderStrings() {
    }

    static final String MENU_OFF = "Шифрование Spidergram";
    static final String TITLE = "Шифрование Spidergram";
    static final String INPUT_HINT = "Зашифрованное сообщение";

    // ---- the lock next to the paperclip

    static final String LOCK_DESC_ON = "Шифрование включено";
    static final String LOCK_DESC_OFF = "Шифрование выключено";
    static final String LOCK_DESC_WAIT = "Шифрование: ждём подтверждения устройства";
    static final String LOCK_ON_TOPIC = "Шифрование в этой теме включено";
    static final String LOCK_OFF_TOPIC = "Шифрование в этой теме выключено: сообщения уходят обычным текстом";
    static final String LOCK_ON_CHAT = "Шифрование в этом чате включено";
    static final String LOCK_OFF_CHAT = "Шифрование в этом чате выключено: сообщения уходят обычным текстом";
    static final String LOCK_INFO = "Код этого устройства:\n%1$s\n\n%2$s";
    static final String LOCK_STATE_ON = "Устройство подтверждено, ваши сообщения здесь шифруются.";
    static final String LOCK_STATE_OFF_TOPIC = "Устройство подтверждено, но в этой теме шифрование выключено. Нажмите на замок, чтобы включить.";
    static final String LOCK_STATE_OFF_CHAT = "Устройство подтверждено, но в этом чате шифрование выключено. Нажмите на замок, чтобы включить.";
    static final String LOCK_STATE_WAIT = "Ждём, пока это устройство подтвердит админ (в личке — собеседник). До этого ваши сообщения уходят без шифрования.\n\n"
            + "У вас могут спросить этот код: сверяйте его голосом или вживую, не в этом чате.";
    static final String RELAY_STATE_OK = "Запасной канал: на связи (ответ %s).";
    static final String RELAY_STATE_ERROR = "Запасной канал не отвечает: %1$s. Последний ответ: %2$s.";
    static final String RELAY_STATE_NEVER = "не было";
    static final String RELAY_STATE_UNKNOWN = "Запасной канал: ещё не проверялся.";
    static final String LOCK_SETTINGS = "Настройки";
    static final String DEVICES_SHORT = "Устройства";
    static final String AUTO_JOINED = "Spidergram подключился к шифрованию этого чата";

    // ---- admins' screen

    static final String SCREEN_TITLE = "Шифрование";
    static final String SCREEN_ON = "Шифрование включено";
    static final String SCREEN_ON_SUB = "ключ сменится через %d дн. · %d %s";
    static final String SCREEN_WAIT = "Ждём ключ чата";
    static final String SCREEN_WAIT_SUB = "его пришлёт другой участник, когда подтвердит это устройство";
    static final String SCREEN_LEGACY = "Ключ из старой версии";
    static final String SCREEN_LEGACY_SUB = "создан вручную, сам не меняется";
    static final String SCREEN_OFF = "Шифрование выключено";
    static final String SCREEN_OFF_SUB = "сообщения в этом чате идут обычным текстом";
    static final String SCREEN_OFF_INFO = "Spidergram у собеседников подключится сам: рядом со скрепкой появится замок. "
            + "Новые устройства подтверждают админы (в личке — оба собеседника). Без Spidergram вместо текста видно 🔒 и свёрнутые иероглифы.";
    static final String SCREEN_PENDING = "Ждёт подтверждения";
    static final String SCREEN_PENDING_INFO = "Код сверяйте голосом или вживую, не в этом чате: у владельца он открывается долгим нажатием на замок у скрепки.";
    static final String SCREEN_NEW_DEVICE = " · новое устройство";
    static final String SCREEN_MY_NEW_DEVICE = "Вы · новое устройство";
    static final String SCREEN_CODE = "код %s";
    static final String SCREEN_DEVICES = "Устройства в чате";
    static final String SCREEN_THIS_PHONE = "Этот телефон";
    static final String SCREEN_MY_CODE = "мой код %s";
    static final String SCREEN_TRUSTED = "подтверждён";
    static final String SCREEN_TRUSTED_BY_ME = "подтверждён вами";
    static final String SCREEN_TRUSTED_BY = "подтвердил(а): %s";
    static final String SCREEN_REJECTED = "отклонён";
    static final String SCREEN_PENDING_SHORT = "ждёт подтверждения";
    static final String SCREEN_DEVICES_INFO = "Нажмите на устройство, чтобы увидеть его код или отклонить его.";
    static final String SCREEN_DEVICES_EMPTY = "Других устройств со Spidergram в этом чате пока нет.";
    static final String SCREEN_MORE = "Дополнительно";
    static final String SCREEN_KEEP = "Ключи старше 90 дней удаляются сами: прочитанное остаётся на телефоне, копии на серверах Telegram больше никто не расшифрует.";
    static final String ROTATED = "Новый ключ разослан";

    // ---- admins' menu (texts shared with the screen)

    static final String STATUS_NONE = "В этом чате шифрования нет.\n\n"
            + "Включите его, и Spidergram у участников подключится сам: рядом со скрепкой появится замок. "
            + "Новые устройства подтверждают админы (в личке — оба собеседника).\n\n"
            + "Без Spidergram вместо текста видно 🔒 и свёрнутые иероглифы.";
    static final String STATUS_LEGACY = "В этом чате есть ключ из старой версии Spidergram, созданный вручную.\n\n"
            + "Включите шифрование, чтобы ключи раздавались и менялись сами.";
    static final String STATUS_AUTO_ON = "Шифрование включено.\n"
            + "Ключ чата от %s, сменится через %d дн. или раньше, если кто-то выйдет из чата.\n"
            + "Устройств со Spidergram в чате: %d.";
    static final String STATUS_AUTO_WAIT = "Шифрование включено. Ждём ключ чата: он придёт, когда другой участник "
            + "подтвердит это устройство и будет в сети.\nУстройств со Spidergram в чате: %d.";
    static final String STATUS_KEEP = "\nКлючи старше 90 дней удаляются сами.";
    static final String STATUS_PENDING = "\nЖдут подтверждения: %d (см. «Устройства и коды»).";
    static final String EXPIRED = "🔒 Spidergram: сообщение старше 90 дней, его ключ удалён по сроку хранения";
    static final String ENABLE_AUTO = "Включить шифрование в чате";
    static final String ROTATE_NOW = "Сменить ключ сейчас";
    static final String CREATE_GROUP_KEY = "Не ждать: создать новый ключ чата";
    static final String DISABLE_AUTO = "Отключить автообмен ключами";
    static final String ENABLED = "Шифрование включено. Spidergram у участников подключится сам";
    static final String ROTATE_NOW_CONFIRM = "Будет создан новый ключ чата и разослан всем участникам со Spidergram. Старые сообщения останутся читаемыми.";
    static final String DISABLE_AUTO_CONFIRM = "Spidergram на этом устройстве перестанет отвечать на запросы ключей и менять ключ по расписанию. Имеющиеся ключи останутся.";
    static final String DELETE = "Удалить ключи этого чата";
    static final String DELETE_CONFIRM = "Ключи этого чата будут удалены с устройства. Уже расшифрованные сообщения останутся в кэше, "
            + "новые придут шифротекстом. Вернуть ключи можно, только снова включив шифрование и дождавшись подтверждения.";

    // ---- what key-exchange messages show in the chat

    static final String CONTROL_ANNOUNCE = "🔑 Spidergram: подтверждённое устройство подключилось к шифрованию. Код %s";
    static final String CONTROL_ANNOUNCE_SELF = "🔑 Spidergram: это устройство подключилось к шифрованию";
    static final String CONTROL_ANNOUNCE_PENDING = "🔑 Spidergram: новое устройство ждёт подтверждения, код %s. "
            + "Ключей оно не получит, пока его не подтвердит админ (в личке — собеседник).";
    static final String CONTROL_ANNOUNCE_MY_ACCOUNT = "⚠️ Spidergram: новое устройство в ВАШЕМ аккаунте, код %s. "
            + "Если это вы, подтвердите его в окне, которое появится в этом чате. "
            + "Если не вы, ваш аккаунт Telegram в чужих руках: отклоните устройство и завершите чужие сеансы в настройках Telegram.";
    static final String CONTROL_ANNOUNCE_REJECTED = "⛔ Spidergram: отклонённое устройство снова просит ключ, ему не ответят. Код %s";
    static final String CONTROL_KEYS = "🔑 Spidergram: ключ чата разослан (%d устр.)";
    static final String CONTROL_KEYS_MINE = "🔑 Spidergram: получен ключ чата";
    static final String CONTROL_KEYS_HELD = "🔑 Spidergram: пришёл ключ чата от неподтверждённого устройства. "
            + "Он не используется, пока вы не подтвердите отправителя.";
    static final String CONTROL_VOUCH = "✅ Spidergram: подтверждено устройство: %s, код %s";
    static final String CONTROL_VOUCH_ME = "✅ Spidergram: это устройство подтверждено";
    static final String CONTROL_VOUCH_MY_ACCOUNT = "⚠️ Spidergram: подтверждено новое устройство в вашем аккаунте, код %s. "
            + "Если оно не ваше, отклоните его: долгое нажатие на замок у скрепки → Устройства.";
    static final String CONTROL_REJECT = "⛔ Spidergram: отклонено устройство: %s, код %s.";
    static final String CONTROL_REJECT_ME = "⛔ Spidergram: это устройство отклонено участником чата. Новые ключи чата ему не выдаются.";
    static final String CONTROL_FORGED = "⚠️ Spidergram: служебное сообщение не прошло проверку подписи и проигнорировано";
    static final String CONTROL_KEY_CHANGED = "⚠️ Spidergram: у этого устройства сменились ключи, сообщение проигнорировано. "
            + "Если участник не переустанавливал Spidergram, сверьте коды устройств.";

    // ---- devices and approvals

    static final String DEVICES = "Устройства и коды";
    static final String DEVICES_HEAD = "Код этого устройства: %s\n\n✅ подтверждено · ⏳ ждёт · ⛔ отклонено";
    static final String DEVICES_EMPTY = "\n\nДругих устройств со Spidergram в этом чате пока нет.";
    static final String DEVICE_MY_ACCOUNT = "Вы (другое устройство)";
    static final String DEVICE_LEFT = " (вышел из чата)";
    static final String DEVICE_CODE = "Код: %s\n\n";
    static final String DEVICE_TRUSTED = "Подтверждено.";
    static final String DEVICE_TRUSTED_BY = "Подтверждено, подтвердил(а): %s.";
    static final String DEVICE_PENDING = "Ждёт подтверждения. Ключей не получает.";
    static final String DEVICE_PENDING_OWNER = "Ждёт подтверждения от самого владельца с его старого устройства. Ключей не получает.";
    static final String DEVICE_REJECTED = "Отклонено. Ключей не получает, его ключи не принимаются.";
    static final String DEVICE_ADMINS_DECIDE = "\n\nНовые устройства подтверждают админы чата (в личке — оба собеседника).";
    static final String APPROVE = "Подтвердить";
    static final String REJECT = "Отклонить";
    static final String LATER = "Позже";
    static final String PROMPT_TITLE = "Новое устройство";
    static final String PROMPT_OTHER = "%1$s подключает к шифрованию новое устройство.\nКод: %2$s\n\n"
            + "Подтвердите, только если это действительно телефон этого человека. Надёжнее всего сверить код голосом или вживую: "
            + "у владельца он открывается долгим нажатием на замок у скрепки. Ваше подтверждение увидят все участники.";
    static final String PROMPT_SENT_KEY = "%1$s прислал(а) вам ключ этого чата.\nКод устройства: %2$s\n\n"
            + "Примите его, если это действительно ваш собеседник. Надёжнее всего сверить код голосом или вживую: "
            + "у отправителя он открывается долгим нажатием на замок у скрепки.";
    static final String PROMPT_MY_ACCOUNT = "В вашем аккаунте появилось новое устройство Spidergram.\nКод: %s\n\n"
            + "Это вы (новый телефон или переустановка)? Сверьте код с экраном того устройства: долгое нажатие на замок у скрепки.\n\n"
            + "Если не вы, ваш аккаунт Telegram в чужих руках: нажмите «Отклонить» и завершите чужие сеансы в настройках Telegram.";
    static final String APPROVE_CONFIRM = "Сверили код %s с владельцем? После подтверждения устройство получит ключи чата, "
            + "а все участники увидят ваше подтверждение.";
    static final String REJECT_CONFIRM = "Устройство больше не получит ключей, а если оно уже было подтверждено, ключ чата сразу сменится. "
            + "Что оно уже успело прочитать, вернуть нельзя. Отклонение окончательное, его увидят все участники.";
    static final String REJECT_ALSO = "\n\nВместе с ним потеряют подтверждение (их придётся подтвердить заново): %s.";
    static final String APPROVE_OWNER = "У владельца (%s) уже есть подтверждённое устройство. Новое должен подтвердить он сам со старого "
            + "устройства: так угонщик аккаунта не получит ключи.\n\nЕсли старый телефон потерян, сначала отклоните старое устройство, "
            + "а потом подтвердите новое.";
    static final String APPROVED = "Устройство подтверждено";
    static final String REJECTED_DONE = "Устройство отклонено";

    // ---- notifications (Telegram settings)

    static final String NOTIFY_TITLE = "Шифрованные сообщения";
    static final String NOTIFY_NEVER = "Никогда";
    static final String NOTIFY_ABOUT_ME = "Теги и ответы";
    static final String NOTIFY_ALL = "Все, без текста";
    static final String NOTIFY_TEXT = "🔒 Шифрованное сообщение";
    static final String NOTIFY_TEXT_TAG = "🔒 Отметил(а) вас в шифрованном сообщении";
    static final String NOTIFY_TEXT_REPLY = "🔒 Ответил(а) вам шифрованным сообщением";

    // ---- updates (Telegram settings)

    static final String CHECK_UPDATES = "Обновления Spidergram";
    static final String UPDATE_LATEST = "У вас последняя версия Spidergram";
    static final String UPDATE_FAILED = "Не удалось связаться с GitHub, попробуйте позже";
    static final String UPDATE_UNAVAILABLE = "В этой сборке обновления не поддерживаются";

    static final String CANCEL = "Отмена";
    static final String OK = "Готово";
    static final String CONTINUE = "Продолжить";

    static final String MEDIA_MISMATCH = "⚠️ Spidergram: вложение не совпадает со своим зашифрованным описанием и не показано";
    static final String RELAY_STORAGE_FULL = "Spidergram: хранилище запасного канала заполнено файлами последнего часа, этот не отправлен. Место освободится само, попробуйте позже или отправьте его с Telegram";
    static final String QUOTE_LEFT_OUT = "Spidergram: цитата из зашифрованного сообщения не отправлена, потому что этот чат не шифруется";
    static final String REUPLOAD_FAILED = "Spidergram: не удалось скачать файл, чтобы отправить его зашифрованным. Попробуйте ещё раз";

    static String blocked(String reason) {
        if ("media".equals(reason)) {
            return "Spidergram: этот тип вложения (опрос, список задач, игра, файл по ссылке) нельзя зашифровать, сообщение не отправлено";
        } else if ("media_plain".equals(reason)) {
            return "Spidergram: файл не был зашифрован при загрузке, сообщение не отправлено. Отправьте его ещё раз";
        } else if ("forward_key".equals(reason)) {
            return "Spidergram: на этом телефоне больше нет ключей чата, откуда сообщение, поэтому зашифровать пересылку нечем. Сообщение не отправлено";
        } else if ("relay_media".equals(reason)) {
            return "Spidergram: у сообщения, которое ушло запасным каналом, можно изменить текст, но не файл. Отправьте новый файл отдельно";
        } else if ("live_location".equals(reason)) {
            return "Spidergram: трансляцию геопозиции нельзя зашифровать, отправьте обычную геометку";
        } else if ("spider_elsewhere".equals(reason)) {
            return "Spidergram: это зашифрованное вложение из другого чата, здесь его не прочитают. Сохраните файл и отправьте заново";
        } else if ("too_long_caption".equals(reason)) {
            return "Spidergram: подпись не помещается рядом с ключом файла, сократите её";
        } else if ("rich".equals(reason)) {
            return "Spidergram: расширенное форматирование не шифруется, отправьте обычным текстом";
        } else if ("too_long".equals(reason)) {
            return "Spidergram: в зашифрованном виде текст не помещается, сократите его или уберите часть форматирования";
        }
        return "Spidergram: не удалось зашифровать, сообщение не отправлено";
    }
}
