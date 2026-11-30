/*
 * Styxgram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.styx;

/** Interface texts of the Styxgram additions (Russian; the app's own strings stay translated). */
final class StyxStrings {

    private StyxStrings() {
    }

    static final String MENU_OFF = "Шифрование Styx";
    static final String MENU_ON = "Шифрование Styx: вкл.";
    static final String TITLE = "Шифрование Styx";
    static final String INPUT_HINT = "Зашифрованное сообщение";

    static final String STATUS_NONE = "В этом чате шифрования нет.\n\n"
            + "Включите его, и Styxgram сам опубликует открытый ключ этого устройства, а ключ группы получит "
            + "от участников со Styxgram или создаст новый. Обмен постквантовый: X25519 + ML-KEM-768, подпись Ed25519.\n\n"
            + "Участники без Styxgram увидят вместо текста 🔒 и иероглифы.";
    static final String STATUS_AUTO_ON = "Шифрование включено, ключи раздаются автоматически.\n"
            + "Ключ группы от %s, сменится через %d дн. или раньше, если кто-то выйдет из чата.\n"
            + "Устройств со Styxgram в чате: %d.";
    static final String STATUS_AUTO_WAIT = "Шифрование включено. Ждём ключ группы от участников со Styxgram: "
            + "он придёт, когда кто-то из них будет в сети.\nУстройств со Styxgram в чате: %d.";
    static final String STATUS_SEND_OFF = "\nОтправка сейчас НЕ шифруется.";
    static final String ENABLE_AUTO = "Включить шифрование";
    static final String ENABLE_AUTO_TOO = "Включить автообмен ключами";
    static final String CODES = "Коды безопасности";
    static final String ROTATE_NOW = "Сменить ключ сейчас";
    static final String CREATE_GROUP_KEY = "Не ждать: создать новый ключ группы";
    static final String DISABLE_AUTO = "Отключить автообмен ключами";
    static final String MANUAL_CREATE = "Создать ключ вручную (QR)";
    static final String ENABLED = "Шифрование включено, ключи раздаются автоматически";
    static final String ROTATE_NOW_CONFIRM = "Будет создан новый ключ группы и разослан всем участникам со Styxgram. Старые сообщения останутся читаемыми.";
    static final String DISABLE_AUTO_CONFIRM = "Styxgram перестанет отвечать на запросы ключей и менять ключ по расписанию. Имеющиеся ключи останутся.";
    static final String CODES_HEAD = "Ваш код: %s\n\nСверьте коды при встрече или по телефону: если у друга на экране для вас тот же код, "
            + "между вами никто не подменил ключи, даже сервер Telegram.\n\n";
    static final String CODES_EMPTY = "Других устройств со Styxgram в этом чате пока нет.";
    static final String CODES_LEFT = " (вышел из чата)";

    static final String CONTROL_ANNOUNCE = "🔑 Styxgram: устройство подключилось к шифрованию. Код безопасности %s";
    static final String CONTROL_ANNOUNCE_SELF = "🔑 Styxgram: это устройство подключилось к шифрованию";
    static final String CONTROL_KEYS = "🔑 Styxgram: ключ группы разослан (%d устр.)";
    static final String CONTROL_KEYS_MINE = "🔑 Styxgram: получен ключ группы";
    static final String CONTROL_FORGED = "⚠️ Styxgram: служебное сообщение не прошло проверку подписи и проигнорировано";
    static final String CONTROL_KEY_CHANGED = "⚠️ Styxgram: у этого устройства сменились ключи, сообщение проигнорировано. "
            + "Если участник не переустанавливал Styxgram, сверьте коды безопасности.";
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

    static final String CREATED = "Ключ создан. Покажите его участникам как QR или передайте через Styx.";
    static final String IMPORTED = "Ключ добавлен, отпечаток %s";
    static final String COPIED = "Ключ скопирован. Не отправляйте его обычным сообщением в Telegram.";
    static final String BAD_KEY = "В буфере обмена нет ключа Styxgram (он начинается с styxgram1:)";
    static final String OTHER_CHAT = "Этот ключ уже привязан к другому чату";
    static final String QR_HELP = "Отсканируйте камерой телефона, скопируйте текст и вставьте его в Styxgram: меню чата → Шифрование Styx.";
    static final String ROTATE_CONFIRM = "Новый ключ будет шифровать всё, что вы отправите. Старый останется, чтобы читать прошлые сообщения. "
            + "Раздайте новый ключ всем, кто должен читать чат: без него они не прочитают ваши новые сообщения.";
    static final String DELETE_CONFIRM = "Ключи этого чата будут удалены с устройства. Уже расшифрованные сообщения останутся в кэше, "
            + "новые придут шифротекстом. Без копии ключа вернуть его нельзя.";
    static final String CANCEL = "Отмена";
    static final String OK = "Готово";
    static final String CONTINUE = "Продолжить";

    static String blocked(String reason) {
        if ("media".equals(reason)) {
            return "Styxgram: этот тип вложения (опрос, контакт, место, ссылка) нельзя зашифровать, сообщение не отправлено";
        } else if ("rich".equals(reason)) {
            return "Styxgram: расширенное форматирование не шифруется, отправьте обычным текстом";
        } else if ("too_long".equals(reason)) {
            return "Styxgram: в зашифрованном виде текст не помещается, сократите его или уберите часть форматирования";
        }
        return "Styxgram: не удалось зашифровать, сообщение не отправлено";
    }
}
