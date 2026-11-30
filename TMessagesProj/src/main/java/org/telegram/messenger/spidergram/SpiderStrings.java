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
    static final String MENU_ON = "Шифрование Spidergram: вкл.";
    static final String TITLE = "Шифрование Spidergram";
    static final String INPUT_HINT = "Зашифрованное сообщение";

    static final String STATUS_NONE = "В этом чате шифрования нет.\n\n"
            + "Включите его, и Spidergram сам опубликует открытый ключ этого устройства. Ключ группы оно получит "
            + "от участников со Spidergram, когда они подтвердят устройство, или создаст новый. "
            + "Обмен постквантовый: X25519 + ML-KEM-768, подпись Ed25519.\n\n"
            + "Участники без Spidergram увидят вместо текста 🔒 и иероглифы.";
    static final String STATUS_AUTO_ON = "Шифрование включено, ключи раздаются подтверждённым устройствам.\n"
            + "Ключ группы от %s, сменится через %d дн. или раньше, если кто-то выйдет из чата.\n"
            + "Устройств со Spidergram в чате: %d.";
    static final String STATUS_AUTO_WAIT = "Шифрование включено. Ждём ключ группы от участников со Spidergram: "
            + "он придёт, когда кто-то из них подтвердит это устройство и будет в сети.\nУстройств со Spidergram в чате: %d.";
    static final String STATUS_SEND_OFF = "\nОтправка сейчас НЕ шифруется.";
    static final String STATUS_KEEP = "\nКлючи старше 90 дней удаляются сами: прочитанное остаётся в памяти телефона, а копии на серверах Telegram больше никто не расшифрует.";
    static final String EXPIRED = "🔒 Spidergram: сообщение старше 90 дней, его ключ удалён по сроку хранения";
    static final String ENABLE_AUTO = "Включить шифрование";
    static final String ENABLE_AUTO_TOO = "Включить автообмен ключами";
    static final String ROTATE_NOW = "Сменить ключ сейчас";
    static final String CREATE_GROUP_KEY = "Не ждать: создать новый ключ группы";
    static final String DISABLE_AUTO = "Отключить автообмен ключами";
    static final String MANUAL_CREATE = "Создать ключ вручную (QR)";
    static final String ENABLED = "Шифрование включено. Участникам со Spidergram нужно подтвердить это устройство";
    static final String ROTATE_NOW_CONFIRM = "Будет создан новый ключ группы и разослан всем участникам со Spidergram. Старые сообщения останутся читаемыми.";
    static final String DISABLE_AUTO_CONFIRM = "Spidergram перестанет отвечать на запросы ключей и менять ключ по расписанию. Имеющиеся ключи останутся.";

    static final String CONTROL_ANNOUNCE = "🔑 Spidergram: подтверждённое устройство подключилось к шифрованию. Код %s";
    static final String CONTROL_ANNOUNCE_SELF = "🔑 Spidergram: это устройство подключилось к шифрованию";
    static final String CONTROL_ANNOUNCE_PENDING = "🔑 Spidergram: новое устройство ждёт подтверждения, код %s. "
            + "Ключей оно не получит, пока кто-нибудь из участников его не подтвердит.";
    static final String CONTROL_ANNOUNCE_MY_ACCOUNT = "⚠️ Spidergram: новое устройство в ВАШЕМ аккаунте, код %s. "
            + "Если это вы, подтвердите его: меню чата → Шифрование Spidergram → Устройства и коды. "
            + "Если не вы, ваш аккаунт Telegram в чужих руках: отклоните устройство и завершите чужие сеансы в настройках Telegram.";
    static final String CONTROL_ANNOUNCE_REJECTED = "⛔ Spidergram: отклонённое устройство снова просит ключ, ему не ответят. Код %s";
    static final String CONTROL_KEYS = "🔑 Spidergram: ключ группы разослан (%d устр.)";
    static final String CONTROL_KEYS_MINE = "🔑 Spidergram: получен ключ группы";
    static final String CONTROL_KEYS_HELD = "🔑 Spidergram: пришёл ключ группы от неподтверждённого устройства. "
            + "Он не используется, пока вы не подтвердите отправителя.";
    static final String CONTROL_VOUCH = "✅ Spidergram: подтверждено устройство: %s, код %s";
    static final String CONTROL_VOUCH_ME = "✅ Spidergram: это устройство подтверждено";
    static final String CONTROL_VOUCH_MY_ACCOUNT = "⚠️ Spidergram: участник подтвердил новое устройство в вашем аккаунте, код %s. "
            + "Если оно не ваше, отклоните его: меню чата → Шифрование Spidergram → Устройства и коды.";
    static final String CONTROL_REJECT = "⛔ Spidergram: отклонено устройство: %s, код %s.";
    static final String CONTROL_REJECT_ME = "⛔ Spidergram: это устройство отклонено участником чата. Новые ключи группы ему не выдаются.";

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
    static final String APPROVE = "Подтвердить";
    static final String REJECT = "Отклонить";
    static final String LATER = "Позже";
    static final String PROMPT_TITLE = "Новое устройство";
    static final String PROMPT_OTHER = "%1$s подключает к шифрованию новое устройство.\nКод: %2$s\n\n"
            + "Подтвердите, только если это действительно телефон этого человека. Надёжнее всего сверить код голосом или вживую: "
            + "у владельца он в меню 🔒 → Устройства и коды. Ваше подтверждение увидят все участники.";
    static final String PROMPT_SENT_KEY = "%1$s прислал(а) вам ключ этого чата.\nКод устройства: %2$s\n\n"
            + "Примите его, если это действительно ваш собеседник. Надёжнее всего сверить код голосом или вживую: "
            + "у владельца он в меню 🔒 → Устройства и коды.";
    static final String PROMPT_MY_ACCOUNT = "В вашем аккаунте появилось новое устройство Spidergram.\nКод: %s\n\n"
            + "Это вы (новый телефон или переустановка)? Сверьте код с экраном того устройства: меню 🔒 → Устройства и коды.\n\n"
            + "Если не вы, ваш аккаунт Telegram в чужих руках: нажмите «Отклонить» и завершите чужие сеансы в настройках Telegram.";
    static final String APPROVE_CONFIRM = "Сверили код %s с владельцем? После подтверждения устройство получит ключи чата, "
            + "а все участники увидят ваше подтверждение.";
    static final String REJECT_CONFIRM = "Устройство больше не получит ключей, а если оно уже было подтверждено, ключ группы сразу сменится. "
            + "Что оно уже успело прочитать, вернуть нельзя. Отклонение окончательное, его увидят все участники.";
    static final String REJECT_ALSO = "\n\nВместе с ним потеряют подтверждение (их придётся подтвердить заново): %s.";
    static final String APPROVE_OWNER = "У владельца (%s) уже есть подтверждённое устройство. Новое должен подтвердить он сам со старого "
            + "устройства: так угонщик аккаунта не получит ключи.\n\nЕсли старый телефон потерян, сначала отклоните старое устройство, "
            + "а потом подтвердите новое.";
    static final String APPROVED = "Устройство подтверждено";
    static final String REJECTED_DONE = "Устройство отклонено";
    static final String STATUS_PENDING = "\nЖдут подтверждения: %d (см. «Устройства и коды»).";

    static final String CHECK_UPDATES = "Проверить обновления Spidergram";
    static final String UPDATE_LATEST = "У вас последняя версия Spidergram";
    static final String UPDATE_FAILED = "Не удалось связаться с GitHub, попробуйте позже";
    static final String UPDATE_UNAVAILABLE = "В этой сборке обновления не поддерживаются";
    static final String CONTROL_FORGED = "⚠️ Spidergram: служебное сообщение не прошло проверку подписи и проигнорировано";
    static final String CONTROL_KEY_CHANGED = "⚠️ Spidergram: у этого устройства сменились ключи, сообщение проигнорировано. "
            + "Если участник не переустанавливал Spidergram, сверьте коды безопасности.";
    static final String STATUS_ON = "Отправка шифруется. Отпечаток ключа: %s\nСверьте его с друзьями: у всех он должен совпадать.";
    static final String STATUS_OFF = "Отправка НЕ шифруется (ключ сохранён, входящие расшифровываются). Отпечаток ключа: %s";
    static final String STATUS_OLD = "\nСтарых ключей для чтения: %d.";

    static final String CREATE = "Создать новый ключ";
    static final String PASTE = "Вставить ключ из буфера обмена";
    static final String SHOW_QR = "Показать ключ (QR)";
    static final String COPY = "Скопировать ключ";
    static final String SEND_OFF = "Выключить шифрование отправки";
    static final String SEND_ON = "Включить шифрование отправки";
    static final String ROTATE = "Сменить ключ";
    static final String DELETE = "Удалить ключи этого чата";

    static final String CREATED = "Ключ создан. Покажите его участникам как QR при встрече, обычным сообщением в Telegram не отправляйте.";
    static final String IMPORTED = "Ключ добавлен, отпечаток %s";
    static final String COPIED = "Ключ скопирован. Не отправляйте его обычным сообщением в Telegram.";
    static final String BAD_KEY = "В буфере обмена нет ключа Spidergram (он начинается с spidergram1:)";
    static final String OTHER_CHAT = "Этот ключ уже привязан к другому чату";
    static final String QR_HELP = "Отсканируйте камерой телефона, скопируйте текст и вставьте его в Spidergram: меню чата → Шифрование Spidergram.";
    static final String ROTATE_CONFIRM = "Новый ключ будет шифровать всё, что вы отправите. Старый останется, чтобы читать прошлые сообщения. "
            + "Раздайте новый ключ всем, кто должен читать чат: без него они не прочитают ваши новые сообщения.";
    static final String DELETE_CONFIRM = "Ключи этого чата будут удалены с устройства. Уже расшифрованные сообщения останутся в кэше, "
            + "новые придут шифротекстом. Без копии ключа вернуть его нельзя.";
    static final String CANCEL = "Отмена";
    static final String OK = "Готово";
    static final String CONTINUE = "Продолжить";

    static final String MEDIA_MISMATCH = "⚠️ Spidergram: вложение не совпадает со своим зашифрованным описанием и не показано";
    static final String REUPLOAD_FAILED = "Spidergram: не удалось скачать файл, чтобы отправить его зашифрованным. Попробуйте ещё раз";

    static String blocked(String reason) {
        if ("media".equals(reason)) {
            return "Spidergram: этот тип вложения (опрос, список задач, игра, файл по ссылке) нельзя зашифровать, сообщение не отправлено";
        } else if ("media_plain".equals(reason)) {
            return "Spidergram: файл не был зашифрован при загрузке, сообщение не отправлено. Отправьте его ещё раз";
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
