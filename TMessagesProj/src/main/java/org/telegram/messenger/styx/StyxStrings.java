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

    static final String STATUS_NONE = "В этом чате шифрования нет. Создайте ключ и раздайте его участникам "
            + "лично (QR с экрана на экран) или через Styx. Обычным сообщением в Telegram ключ не отправляйте.\n\n"
            + "Участники без Styxgram и без ключа увидят вместо текста 🔒 и иероглифы.";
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
