/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

/** Interface texts of the Spidergram additions (Russian; the app's own strings stay translated). */
final class SpiderStrings {

    private SpiderStrings() {
    }

    static final String MENU_OFF = "Защита чата";
    static final String TITLE = "Защита чата";
    static final String INPUT_HINT = "Зашифрованное сообщение";
    static final String INPUT_HINT_WAIT = "Ждём ключ шифрования";

    // ---- the lock next to the paperclip

    static final String LOCK_DESC_ON = "Шифрование включено";
    static final String LOCK_DESC_OFF = "Шифрование выключено";
    static final String LOCK_DESC_WAIT = "Шифрование: ждём ключ";
    static final String LOCK_ON_TOPIC = "Шифрование в этой теме включено";
    static final String LOCK_OFF_TOPIC = "Шифрование в этой теме выключено: сообщения уходят обычным текстом";
    static final String LOCK_ON_CHAT = "Шифрование в этом чате включено";
    static final String LOCK_OFF_CHAT = "Шифрование в этом чате выключено: сообщения уходят обычным текстом";
    static final String LOCK_INFO = "Код этого устройства:\n%1$s\n\n%2$s";
    static final String LOCK_STATE_ON = "Шифрование активно, ваши сообщения здесь шифруются.";
    static final String LOCK_STATE_OFF_TOPIC = "В этой теме шифрование выключено. Нажмите на замок, чтобы включить.";
    static final String LOCK_STATE_OFF_CHAT = "В этом чате шифрование выключено. Нажмите на замок, чтобы включить.";
    static final String LOCK_STATE_WAIT = "Ждём ключ чата: в группе новое устройство подтверждает админ. До этого сообщения могут уйти только без шифрования, и Spidergram сначала спросит вас об этом.\n\n"
            + "У вас могут спросить этот код: сверяйте его голосом или вживую, не в этом чате.";
    static final String LOCK_STATE_WAIT_DM = "Ждём ключ шифрования: он придёт автоматически, как только собеседник откроет этот чат в Spidergram. До этого сообщения могут уйти только без шифрования, и Spidergram сначала спросит вас об этом.\n\n"
            + "По желанию вы можете сверить этот код с собеседником голосом или вживую.";
    static final String RELAY_STATE_OK = "Запасной канал: на связи (ответ %s).";
    static final String RELAY_STATE_ERROR = "Запасной канал не отвечает: %1$s. Последний ответ: %2$s.";
    static final String RELAY_STATE_NEVER = "не было";
    static final String RELAY_STATE_UNKNOWN = "Запасной канал: ещё не проверялся.";
    static final String LOCK_SETTINGS = "Настройки";
    static final String DEVICES_SHORT = "Устройства";
    static final String AUTO_JOINED = "Spidergram подключился к шифрованию этого чата";
    static final String BACKUP_FILE_NOT_SAVED = "📎 Файл не сохранялся в копии";

    // ---- the first message in a chat that has no key yet

    static final String ASK_PLAIN_TITLE = "Отправить без шифрования?";
    static final String ASK_PLAIN_GROUP = "Ключ этого чата ещё не пришёл: его дадут, когда админ подтвердит ваше устройство. Сейчас сообщение уйдёт обычным, и Telegram сможет его прочитать.\n\n"
            + "До прихода ключа этот вопрос больше не появится.";
    static final String ASK_PLAIN_DM = "Ключ шифрования ещё не пришёл: он придёт сам, когда собеседник откроет этот чат в Spidergram. Сейчас сообщение уйдёт обычным, и Telegram сможет его прочитать.\n\n"
            + "До прихода ключа этот вопрос больше не появится.";
    static final String ASK_PLAIN_MANY = "Ключ шифрования ещё не пришёл в этих чатах: %s. Туда сообщение уйдёт обычным, и Telegram сможет его прочитать.\n\n"
            + "До прихода ключа этот вопрос больше не появится.";
    static final String ASK_PLAIN_SEND = "Отправить";
    static final String LOOK_UP = "Найти в Telegram";

    // ---- admins' screen

    static final String SCREEN_TITLE = "Защита чата";
    static final String SCREEN_ON = "Шифрование включено";
    static final String SCREEN_ON_SUB = "ключ сменится через %d дн. · %d %s";
    static final String SCREEN_WAIT = "Ждём ключ чата";
    static final String SCREEN_WAIT_DM = "Ждём ключ шифрования";
    static final String SCREEN_WAIT_SUB = "его пришлёт админ или другой участник после подтверждения";
    static final String SCREEN_WAIT_SUB_DM = "он придёт сам, когда собеседник откроет чат";
    static final String SCREEN_LEGACY = "Ключ из старой версии";
    static final String SCREEN_LEGACY_SUB = "создан вручную, сам не меняется";
    static final String SCREEN_OFF = "Шифрование выключено";
    static final String SCREEN_OFF_SUB = "сообщения в этом чате идут обычным текстом";
    static final String SCREEN_OFF_INFO = "Spidergram у участников подключится сам: рядом со скрепкой появится замок. "
            + "В группах новые устройства подтверждают админы, а в личке они подключаются автоматически (код можно сверить в любой момент). Без Spidergram вместо текста видно 🔒 и свёрнутые иероглифы.";
    static final String SCREEN_OFF_INFO_DM = "Spidergram у собеседника подключится сам, без обязательных подтверждений. "
            + "Вы в любой момент можете сверить код безопасности, а если у собеседника появится новое устройство — придёт предупреждение. Без Spidergram вместо текста видно 🔒 и свёрнутые иероглифы.";
    static final String SCREEN_PENDING = "Ждёт подтверждения";
    static final String SCREEN_PENDING_INFO = "Код сверяйте голосом или вживую, не в этом чате: у владельца он открывается долгим нажатием на замок у скрепки.";
    static final String SCREEN_NEW_DEVICE = " · новое устройство";
    static final String SCREEN_OLD_DEVICE = " · прежнее устройство";
    static final String SCREEN_MY_NEW_DEVICE = "Вы · новое устройство";
    static final String SCREEN_MY_OLD_DEVICE = "Вы · прежнее устройство";
    static final String SCREEN_CODE = "код %s";
    static final String SCREEN_DEVICES = "Устройства в чате";
    static final String SCREEN_THIS_PHONE = "Этот телефон";
    static final String SCREEN_MY_CODE = "код %s";
    static final String SCREEN_TRUSTED = "подтверждён";
    static final String SCREEN_TRUSTED_BY_ME = "подтверждён вами";
    static final String SCREEN_TRUSTED_BY = "подтвердил(а): %s";
    static final String SCREEN_AUTO_UNVERIFIED = "подключено · код не сверялся";
    static final String SCREEN_VERIFIED = "код проверен вами";
    static final String SCREEN_REJECTED = "отклонён";
    static final String SCREEN_PENDING_SHORT = "ждёт подтверждения";
    static final String SCREEN_DEVICES_INFO = "Нажмите на устройство, чтобы сверить его код или отклонить его.";
    static final String SCREEN_DEVICES_EMPTY = "Других устройств со Spidergram в этом чате пока нет.";
    static final String SCREEN_MORE = "Дополнительно";
    static final String SCREEN_KEEP = "Ключи старше 90 дней удаляются сами: прочитанное остаётся на телефоне, копии на серверах Telegram больше никто не расшифрует.";
    static final String ROTATED = "Новый ключ разослан";

    // ---- admins' menu (texts shared with the screen)

    static final String STATUS_NONE = "В этом чате шифрования нет.\n\n"
            + "Включите его, и Spidergram у участников подключится сам: рядом со скрепкой появится замок. "
            + "В группах новые устройства подтверждают админы, а в личке они подключаются автоматически.\n\n"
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
    static final String CREATE_KEY_DM = "Не ждать: создать новый ключ шифрования";
    static final String CREATE_GROUP_KEY_CONFIRM = "Если в группе уже есть общий ключ, создание нового разделит переписку, пока устройства не подтвердят друг друга. Создавайте новый ключ, только если старых ключей ни у кого не осталось.";
    static final String CREATE_KEY_DM_CONFIRM = "Будет создан новый ключ шифрования и сразу отправлен собеседнику.";
    static final String DISABLE_AUTO = "Отключить автообмен ключами";
    static final String ENABLED = "Шифрование включено. Spidergram у участников подключится сам";
    static final String ROTATE_NOW_CONFIRM = "Будет создан новый ключ шифрования и разослан всем доверенным устройствам. Старые сообщения останутся читаемыми.";
    static final String DISABLE_AUTO_CONFIRM = "Spidergram на этом устройстве перестанет отвечать на запросы ключей и менять ключ по расписанию. Имеющиеся ключи останутся.";
    static final String DELETE = "Удалить ключи этого чата";
    static final String DELETE_CONFIRM = "Ключи этого чата будут удалены с устройства. Уже расшифрованные сообщения останутся в кэше, "
            + "новые придут шифротекстом. Вернуть ключи можно, снова включив шифрование и дождавшись выдачи ключа.";
    static final String DELETE_CONFIRM_DM = "Ключи этого чата будут удалены с устройства. Уже расшифрованные сообщения останутся в кэше, "
            + "новые придут шифротекстом. Вернуть шифрование можно, снова включив его.";

    // ---- what key-exchange messages show in the chat

    static final String CONTROL_ANNOUNCE = "🔑 Spidergram: подтверждённое устройство подключилось к шифрованию. Код %s";
    static final String CONTROL_ANNOUNCE_DM = "🔑 Spidergram: устройство подключилось к шифрованию. Код %s";
    static final String CONTROL_ANNOUNCE_WAITS = "🔑 Spidergram: устройство ждёт подтверждения. Код %s";
    static final String NOT_SAVED = "Не удалось сохранить. Попробуйте ещё раз";
    static final String CONTROL_ANNOUNCE_DM_NEW = "⚠️ Spidergram: у собеседника появилось новое устройство (код %s). "
            + "Если он не менял телефон и не переустанавливал приложение — уточните у него и при необходимости отклоните устройство в настройках шифрования.";
    static final String CONTROL_ANNOUNCE_SELF = "🔑 Spidergram: это устройство подключилось к шифрованию";
    static final String CONTROL_ANNOUNCE_PENDING = "🔑 Spidergram: новое устройство ждёт подтверждения, код %s. "
            + "Ключей оно не получит, пока его не подтвердит админ.";
    static final String CONTROL_ANNOUNCE_MY_ACCOUNT = "⚠️ Spidergram: новое устройство в ВАШЕМ аккаунте, код %s. "
            + "Если это вы, подтвердите его в окне, которое появится в этом чате. "
            + "Если не вы, ваш аккаунт Telegram в чужих руках: отклоните устройство и завершите чужие сеансы в настройках Telegram.";
    static final String CONTROL_ANNOUNCE_OLD_MY_ACCOUNT = "🔑 Spidergram: прежнее устройство вашего аккаунта, код %s";
    static final String CONTROL_ANNOUNCE_MY_ACCOUNT_DM = "⚠️ Spidergram: новое устройство в ВАШЕМ аккаунте (код %s). "
            + "Если это не вы — ваш аккаунт Telegram в чужих руках: откройте настройки шифрования, отклоните устройство и завершите чужие сеансы Telegram.";
    static final String DM_NEW_DEVICE_BULLETIN = "У %1$s новое устройство (код %2$s)";
    static final String DM_MY_NEW_DEVICE_BULLETIN = "Новое устройство в вашем аккаунте (код %s)";
    static final String DM_OTHER_DEVICE_BULLETIN = "У %1$s ещё одно устройство в этом чате (код %2$s)";
    static final String DM_MY_OTHER_DEVICE_BULLETIN = "В этом чате есть ещё одно устройство вашего аккаунта (код %s)";
    static final String DM_NEW_DEVICES_BULLETIN = "Новых устройств в этом чате: %d. Проверьте их в списке";
    static final String CONTROL_ANNOUNCE_REJECTED = "⛔ Spidergram: отклонённое устройство снова просит ключ, ему не ответят. Код %s";
    static final String CONTROL_KEYS = "🔑 Spidergram: ключ чата разослан (%d устр.)";
    static final String CONTROL_KEYS_DM = "🔑 Spidergram: ключ шифрования отправлен (%d устр.)";
    static final String CONTROL_KEYS_MINE = "🔑 Spidergram: получен ключ чата";
    static final String CONTROL_KEYS_MINE_DM = "🔑 Spidergram: получен ключ шифрования";
    static final String CONTROL_KEYS_NEW_DEVICE_DM = "⚠️ Spidergram: ключ шифрования пришёл с нового устройства собеседника (код %s). "
            + "Если он не менял телефон и не переустанавливал приложение — уточните у него и при необходимости отклоните устройство в настройках шифрования.";
    static final String CONTROL_KEYS_NEW_MY_DEVICE_DM = "⚠️ Spidergram: ключ шифрования пришёл с другого устройства ВАШЕГО аккаунта (код %s). "
            + "Если это не вы — ваш аккаунт Telegram в чужих руках: откройте настройки шифрования, отклоните устройство и завершите чужие сеансы Telegram.";
    static final String CONTROL_KEYS_HISTORY = "🔑 Spidergram: получен ключ истории чата";
    static final String CONTROL_KEYS_HISTORY_DM = "🔑 Spidergram: получен ключ истории";
    static final String CONTROL_KEYS_HELD = "🔑 Spidergram: %s прислал(а) ключ чата — подтвердите отправителя, чтобы принять ключ.";
    static final String CONTROL_KEYS_HELD_EXTRA = "🔑 Spidergram: ключ истории чата (ждёт принятия)";
    static final String CONTROL_VOUCH = "✅ Spidergram: подтверждено устройство: %s, код %s";
    static final String CONTROL_VOUCH_NO_CODE = "✅ Spidergram: подтверждено устройство: %s";
    static final String CONTROL_VOUCH_ME = "✅ Spidergram: это устройство подтверждено";
    static final String CONTROL_VOUCH_MY_ACCOUNT = "⚠️ Spidergram: подтверждено новое устройство в вашем аккаунте, код %s. "
            + "Если оно не ваше, отклоните его: долгое нажатие на замок у скрепки → Устройства.";
    static final String CONTROL_VOUCH_MY_ACCOUNT_NO_CODE = "⚠️ Spidergram: подтверждено новое устройство в вашем аккаунте. "
            + "Если оно не ваше, отклоните его: долгое нажатие на замок у скрепки → Устройства.";
    static final String CONTROL_REJECT = "⛔ Spidergram: отклонено устройство: %s, код %s.";
    static final String CONTROL_REJECT_NO_CODE = "⛔ Spidergram: отклонено устройство: %s.";
    static final String CONTROL_REJECT_ME = "⛔ Spidergram: это устройство отклонено участником чата. Новые ключи чата ему не выдаются.";
    static final String CONTROL_FORGED = "⚠️ Spidergram: служебное сообщение не прошло проверку подписи и проигнорировано";
    static final String CONTROL_ANON_UNKNOWN = "⚠️ Spidergram: неизвестное анонимное устройство проигнорировано — выключите анонимность, чтобы подключить устройство";
    static final String CONTROL_KEY_CHANGED = "⚠️ Spidergram: у этого устройства сменились ключи, сообщение проигнорировано. "
            + "Если участник не переустанавливал Spidergram, сверьте коды устройств.";

    /** Wordings of earlier versions: such messages stay in the history of the chats. */
    static final String OLD_ANNOUNCE = "🔑 Spidergram: устройство подключилось к шифрованию. Код безопасности %s";
    static final String OLD_KEYS = "🔑 Spidergram: ключ группы разослан (%d устр.)";
    static final String OLD_KEYS_MINE = "🔑 Spidergram: получен ключ группы";

    // ---- the line that key-exchange messages take together

    static final String KEY_LINE = "🔑 Ключи шифрования";
    static final String KEY_LINE_ME = "Вы";
    static final String KEY_LINE_RAW = "служебное сообщение";
    static final String KEY_LINE_MORE = "и ещё %d";

    // ---- the switch against copying in a private chat (what builds before it show as an ordinary message)

    static final String NO_COPY_ON = "🚫 Spidergram: копировать и пересылать сообщения этого чата теперь нельзя";
    static final String NO_COPY_OFF = "✅ Spidergram: копировать и пересылать сообщения этого чата снова можно";
    static final String NO_COPY = "Запретить копирование";
    static final String NO_COPY_NOTE = "Запрет на копирование и пересылку действует у обоих, Premium не нужен, Telegram о нём не узнаёт. Соблюдает его само приложение: изменённый клиент или фото экрана с другого телефона он не остановит.";
    static final String NO_COPY_OLD_APP = "Собеседнику нужно обновить Spidergram: в старой версии запрет у него не сработает.";
    static final String NO_COPY_THEIRS = "Собеседник запретил копирование и пересылку в этом чате. Снять свой запрет может только он";
    static final String NO_COPY_NEEDS_KEY = "Spidergram: ключ шифрования ещё не пришёл, включите запрет чуть позже";
    static final String NO_COPY_LATER = "Spidergram: шифрование сейчас выключено. Собеседник узнает, что запрет снят, из вашего следующего зашифрованного сообщения";
    static final String NO_COPY_FORWARD = "Spidergram: в чате, откуда эти сообщения, запрещены копирование и пересылка";

    // ---- files that are too large for one message

    static final String PART_LABEL = "Часть %1$d из %2$d · %3$s";
    static final String PARTS_OLD_APP = "Spidergram: файл уйдёт частями. Тем, у кого старая версия, они придут как .001, .002 и так далее, их соединит любой архиватор, например 7-Zip";
    static final String PARTS_NO_ROOM = "Spidergram: для этого файла не хватает места, освободите ещё %s";
    static final String PARTS_WAITING = "Spidergram: файл откроется, когда придут все части, сейчас здесь %1$d из %2$d";
    static final String PARTS_ONLY_SEALED = "Spidergram: такой большой файл можно переслать только в зашифрованный чат";

    // ---- devices and approvals

    static final String DEVICES = "Устройства и коды";
    static final String DEVICES_HEAD = "Код этого устройства: %s\n\n✅ проверено · 🔓 подключено · ⏳ ждёт · ⛔ отклонено";
    static final String DEVICES_EMPTY = "\n\nДругих устройств со Spidergram в этом чате пока нет.";
    static final String DEVICE_MY_ACCOUNT = "Вы (другое устройство)";
    static final String DEVICE_MY_OLD_ACCOUNT = "Вы (прежнее устройство)";
    static final String DEVICE_LEFT = " (вышел из чата)";
    static final String DEVICE_CODE = "Код: %s\nВ старых версиях Spidergram видны только первые 16 цифр.\n\n";
    static final String DEVICE_TRUSTED = "Подтверждено.";
    static final String DEVICE_TRUSTED_BY = "Подтверждено, подтвердил(а): %s.";
    static final String DEVICE_AUTO_UNVERIFIED = "Подключено автоматически. Код безопасности ещё не сверялся.\n\nПо желанию сверьте код голосом или вживую и нажмите «Код сверен».";
    static final String DEVICE_VERIFIED = "Код безопасности проверен вами.";
    static final String DEVICE_PENDING = "Ждёт подтверждения. Ключей не получает.";
    static final String DEVICE_PENDING_UNSAID = "Ждёт подтверждения. Ключей не получает.\n\nЭтот человек выходил из группы, а Telegram скрывает список участников и не говорит, вернулся ли он. Если вы знаете, что он сейчас в группе, подтвердите устройство.";
    static final String DEVICE_PENDING_OLD_MY = "Прежнее устройство вашего аккаунта (подключалось до этого телефона). Если вы вышли из аккаунта или переустановили приложение, подтверждать его не нужно — его можно отклонить.";
    static final String DEVICE_PENDING_OLD_MY_NO_ACT = "Прежнее устройство вашего аккаунта (подключалось до этого телефона). Если вы вышли из аккаунта или переустановили приложение, подтверждать его не нужно.";
    static final String DEVICE_PENDING_WAIT_KEY = "Действия станут доступны после получения ключа чата этим устройством.";
    static final String DEVICE_PENDING_HAS_OTHER = "Ждёт подтверждения. Ключей не получает.\n\nУ этого участника уже есть другое устройство в чате (возможно, он сменил телефон или переустановил приложение).";
    static final String DEVICE_REJECTED = "Отклонено. Ключей не получает, его ключи не принимаются.";
    static final String DEVICE_ADMINS_DECIDE = "\n\nНовые устройства в группе подтверждают админы чата.";
    static final String APPROVE = "Подтвердить";
    static final String VERIFY = "Код сверен";
    static final String UNVERIFY = "Снять отметку";
    static final String VERIFIED_DONE = "Код отмечен как проверенный";
    static final String UNVERIFIED_DONE = "Отметка проверки снята";
    static final String REJECT = "Отклонить";
    static final String LATER = "Позже";
    static final String PROMPT_TITLE = "Новое устройство";
    static final String PROMPT_OTHER = "%1$s подключает к шифрованию новое устройство.\nКод: %2$s\n\n"
            + "Подтвердите, только если это действительно телефон этого человека. Надёжнее всего сверить код голосом или вживую: "
            + "у владельца он открывается долгим нажатием на замок у скрепки. Ваше подтверждение увидят все участники.";
    static final String PROMPT_OTHER_HAS_OTHER = "\n\nУ %s уже есть другое устройство в этом чате — если старый телефон потерян или переустановлен, его лучше отклонить в списке устройств.";
    static final String PROMPT_SENT_KEY = "%1$s прислал(а) вам ключ этого чата.\nКод устройства: %2$s\n\n"
            + "Примите его, если это действительно ваш собеседник. Надёжнее всего сверить код голосом или вживую: "
            + "у отправителя он открывается долгим нажатием на замок у скрепки.";
    static final String PROMPT_MY_ACCOUNT = "В вашем аккаунте появилось новое устройство Spidergram.\nКод: %s\n\n"
            + "Это вы (новый телефон или переустановка)? Сверьте код с экраном того устройства: долгое нажатие на замок у скрепки.\n\n"
            + "Если не вы, ваш аккаунт Telegram в чужих руках: нажмите «Отклонить» и завершите чужие сеансы в настройках Telegram.";
    static final String APPROVE_CONFIRM = "Сверили код %s с владельцем? После подтверждения устройство получит ключи чата, "
            + "а все участники увидят ваше подтверждение.";
    static final String APPROVE_CONFIRM_HAS_OTHER = "У %1$s уже есть другое устройство в этом чате. Сверили код %2$s с владельцем?\n\n"
            + "После подтверждения новое устройство получит ключи чата. Если старый телефон потерян или приложение переустановлено, старое устройство лучше отклонить в списке устройств.";
    static final String REJECT_CONFIRM = "Устройство больше не получит ключей, а если оно уже было подтверждено, ключ чата сразу сменится. "
            + "Что оно уже успело прочитать, вернуть нельзя. Отклонение окончательное, его увидят все участники.";
    static final String REJECT_CONFIRM_DM = "Устройство больше не получит новых ключей, а ключ шифрования сразу сменится. "
            + "Что оно уже успело прочитать, вернуть нельзя.";
    static final String REJECT_CONFIRM_DM_OLD_MY = "\n\nЕсли старый телефон потерян, попросите собеседника тоже отклонить его в списке устройств.";
    static final String REJECT_CONFIRM_LOCAL = "Это устройство будет отклонено на вашем телефоне: его ключи больше не принимаются.";
    static final String REJECT_ALSO = "\n\nВместе с ним потеряют подтверждение (их придётся подтвердить заново): %s.";
    static final String APPROVED = "Устройство подтверждено";
    static final String REJECTED_DONE = "Устройство отклонено";
    static final String APPROVE_ERR_ADMIN = "Подтверждать устройства в группе могут только админы";
    static final String APPROVE_ERR_NO_KEY = "Сначала это устройство должно получить ключ чата";
    static final String APPROVE_ERR_REJECTED = "Это устройство уже отклонено";
    static final String APPROVE_ERR_GONE = "Не удалось подтвердить устройство";

    // ---- ghost mode

    static final String GHOST = "Режим призрака";
    static final String GHOST_ON = "Режим призрака включён: никто не видит, что вы %s";
    static final String GHOST_ON_NOTHING = "Режим призрака включён, но в его настройках ничего не выбрано";
    static final String GHOST_OFF = "Режим призрака выключен: вы снова видны как обычно";
    static final String GHOST_DESC_ON = "Режим призрака включён";
    static final String GHOST_DESC_OFF = "Режим призрака выключен";
    static final String GHOST_SET_UP = "Настроить";
    static final String GHOST_YOU_ONLINE = "в сети";
    static final String GHOST_YOU_READ = "читаете";
    static final String GHOST_YOU_TYPE = "печатаете";
    static final String GHOST_YOU_STORIES = "смотрите истории";
    static final String GHOST_VALUE_ON = "Вкл.";
    static final String GHOST_VALUE_OFF = "Выкл.";

    static final String GHOST_INFO = "Призрак вверху списка чатов включает и выключает режим одним касанием, а долгое нажатие открывает эти настройки. Режим один на все аккаунты в этом телефоне.";
    static final String GHOST_HIDE = "Скрывать";
    static final String GHOST_HIDE_READ = "Отметки о прочтении";
    static final String GHOST_HIDE_ONLINE = "Статус «в сети»";
    static final String GHOST_HIDE_TYPING = "Статус «печатает»";
    static final String GHOST_HIDE_STORIES = "Просмотр историй";
    static final String GHOST_HIDE_INFO = "Вместе с прочтением скрывается, что вы прослушали голосовое или посмотрели кружок. Исчезающие фото, видео и голосовые всё равно сообщают, что их открыли.\n\n"
            + "Когда вы что-то отправляете, Telegram может на секунду показать вас в сети. Приложение сразу это убирает.";
    static final String GHOST_ANSWER = "Прочитано, когда отвечаю";
    static final String GHOST_ANSWER_INFO = "Из ответа и так понятно, что вы всё прочитали, поэтому после вашего сообщения, реакции или голоса в опросе чат отмечается прочитанным. Если выключить, у собеседника останется одна галочка.";
    static final String GHOST_LATER = "Отправлять незаметно";
    static final String GHOST_LATER_INFO = "Сообщения уходят через 12 секунд, как отложенные: тогда Telegram не показывает вас в сети даже на секунду. До отправки они лежат в отложенных сообщениях чата, и чат от них прочитанным не отмечается.";
    static final String GHOST_OPEN = "Исключения";
    static final String GHOST_OPEN_ADD = "Добавить чаты";
    static final String GHOST_OPEN_REMOVE = "Убрать из исключений";
    static final String GHOST_OPEN_INFO = "В этих чатах ничего не скрывается. Только статус «в сети» у Telegram один на всех, на него исключения не действуют.\n\n"
            + "О том, что вы прочитали тайком, знает только этот телефон: на других ваших устройствах такие чаты остаются непрочитанными. Показать прочтение можно в меню чата.\n\n"
            + "Каналы, боты и большие группы отмечаются прочитанными как обычно, там этого никто не видит.";

    static final String GHOST_TELL = "Показать, что прочитано";
    static final String GHOST_TOLD = "Готово, теперь видно, что вы всё прочитали";
    static final String GHOST_SHOW_HERE = "Не скрываться здесь";
    static final String GHOST_HIDE_HERE = "Скрываться здесь";
    static final String GHOST_SHOWN_HERE = "Призрак здесь не действует: видно, что вы читаете и печатаете";
    static final String GHOST_HIDDEN_HERE = "Призрак снова действует и в этом чате";
    static final String GHOST_PUT_OFF = "Уйдёт через 12 секунд, незаметно";

    // ---- notifications

    static final String NOTIFY_TEXT = "🔒 Шифрованное сообщение";
    static final String NOTIFY_TEXT_TAG = "🔒 Отметил(а) вас в шифрованном сообщении";
    static final String NOTIFY_TEXT_REPLY = "🔒 Ответил(а) вам шифрованным сообщением";
    static final String NOTIFY_NOTHING_TEXT = "Новое сообщение";

    // ---- A5 + A6 security & backup screens

    static final String SECURITY_TITLE = "Защита и копия";
    static final String SECURITY_STATUS_OK = "Всё в порядке";
    static final String SECURITY_STATUS_NO_BACKUP = "Сделайте первую копию";
    static final String SECURITY_STATUS_BACKUP_OLD = "Копия старше 30 дней";
    static final String SECURITY_STATUS_BACKUP_FAIL = "Последняя копия не сохранилась";
    static final String SECURITY_STATUS_PENDING = "Ждут подтверждения: %d";
    static final String SECURITY_BACKUP_HEADER = "Резервная копия";
    static final String SECURITY_BACKUP_CREATE = "Создать копию сейчас";
    static final String SECURITY_BACKUP_SETUP = "Настроить и восстановить";
    static final String SECURITY_BACKUP_NEVER = "Копия ещё не создавалась";
    static final String SECURITY_BACKUP_LAST = "Последняя копия: %s";
    static final String SECURITY_CHATS_SECTION = "В шифрованных чатах";
    static final String SECURITY_CHAT_SECTION = "Защита в этом чате";
    static final String SECURITY_MAX_TITLE = "Максимальная защита";
    static final String SECURITY_MAX_SUB = "Включает всё ниже и скрывает уведомления";
    static final String SECURITY_MAX_FORCED_SUB = "Включено максимальной защитой";
    static final String SECURITY_MAX_OFF_TITLE = "Выключить максимальную защиту?";
    static final String SECURITY_MAX_OFF_NO_LOCK = "На телефоне не задан пароль или отпечаток. Лучше включить блокировку экрана в настройках телефона, чтобы никто другой не мог ослабить защиту.";
    static final String SECURITY_MAX_OFF_ANYWAY = "Выключить";
    static final String SECURITY_ALWAYS_ENCRYPT = "Всегда шифровать";
    static final String SECURITY_ALWAYS_ENCRYPT_SUB = "Не даст случайно отправить обычным текстом";
    static final String SECURITY_ALWAYS_ENCRYPT_BANNER = "Этот чат всегда шифруется";
    static final String SECURITY_ALWAYS_ENCRYPT_WAIT = "Этот чат всегда шифруется: сообщение не отправлено, пока не придёт ключ.";
    static final String SECURITY_NO_SCREENSHOTS = "Запретить снимки экрана";
    static final String SECURITY_NO_SCREENSHOTS_SUB = "Скрывает чат от скриншотов и записи экрана";
    static final String SECURITY_NO_KB_LEARN = "Клавиатура не запоминает слова";
    static final String SECURITY_NO_KB_LEARN_SUB = "Просит клавиатуру не сохранять набранное";
    static final String SECURITY_NOTIFY = "Уведомления";
    static final String SECURITY_NOTIFY_NAME_TEXT = "Имя и текст";
    static final String SECURITY_NOTIFY_NAME_ONLY = "Только имя";
    static final String SECURITY_NOTIFY_NOTHING = "Ничего";
    static final String SECURITY_CONFIRM_DEVICES = "Подтверждать новые устройства";
    static final String SECURITY_CONFIRM_DEVICES_SUB = "Новые устройства в личке ждут вашего нажатия";
    static final String SECURITY_CONFIRM_BY_PEER = "Включено собеседником — новые устройства ждут подтверждения";
    static final String SECURITY_PEER_OLD_CONFIRM = "⚠️ Собеседник на старой версии Spidergram — попросите обновиться, чтобы новые устройства ждали подтверждения.";
    static final String SECURITY_NOCOPY_LIST = "Запретить копирование";
    static final String SECURITY_NOCOPY_LIST_SUB = "Включено в личных чатах: %d";
    static final String SECURITY_NOCOPY_LIST_NOTE = "Запрет копирования и пересылки действует у обоих и включается отдельно для каждого личного чата.";
    static final String SECURITY_NOCOPY_EMPTY = "Пока нет шифрованных личных чатов.";
    static final String SECURITY_MY_DEVICES = "Мои устройства";
    static final String SECURITY_CHATS_LIST = "Шифрованные чаты";
    static final String SECURITY_CHATS_EMPTY = "Пока нет чатов с шифрованием Spidergram.";
    static final String SECURITY_TRI_INHERIT = "Как в настройках";
    static final String SECURITY_TRI_ON = "Включено";
    static final String SECURITY_TRI_OFF = "Выключено";
    static final String SECURITY_HISTORY_OFFER_HEADER = "Новое ваше устройство";
    static final String SECURITY_HISTORY_OFFER_TEXT = "Открыть старые сообщения на вашем новом устройстве? (код %s)";
    static final String SECURITY_HISTORY_OFFER_BTN = "Открыть старые сообщения";
    static final String SECURITY_HISTORY_SENT = "История зашифрована и отправлена в «Избранное» для нового устройства";
    static final String SECURITY_HISTORY_FAILED = "Не удалось подготовить перенос истории";

    // ---- backup wizard & settings (A4/A6)

    static final String BACKUP_TITLE = "Резервная копия";
    static final String BACKUP_STEP1_TITLE = "Шаг 1 из 3 — Как работает копия";
    static final String BACKUP_STEP1_BODY = "Копия сохраняет ваши шифрованные переписки и настройки в зашифрованном файле. Ключи чатов и устройства внутрь не попадают. Без 30-значного кода от копии её не откроет никто — даже Telegram.\n\n"
            + "Важно знать:\n"
            + "• Если потерять код от копии, восстановить её невозможно.\n"
            + "• Кто получит и файл, и код, сможет прочитать переписку.\n"
            + "• Удалённые сообщения остаются в старых копиях, пока их не заменят две новые.";
    static final String BACKUP_STEP2_TITLE = "Шаг 2 из 3 — Код от копии";
    static final String BACKUP_STEP2_SUB = "Запишите этот код на бумаге или сохраните в менеджере паролей. Он нужен для открытия копии на новом телефоне.";
    static final String BACKUP_STEP2_COPY = "Скопировать код";
    static final String BACKUP_STEP2_SAVED = "Я сохранил код";
    static final String BACKUP_STEP2_VERIFY_TITLE = "Проверка кода от копии";
    static final String BACKUP_STEP2_VERIFY_MSG = "Введите группы №%1$d и №%2$d вашего кода (по 5 цифр), чтобы убедиться, что он сохранён:";
    static final String BACKUP_STEP2_VERIFY_ERR = "Группы не совпадают — проверьте записанный код.";
    static final String BACKUP_STEP3_TITLE = "Шаг 3 из 3 — Где и что сохранять";
    static final String BACKUP_DEST = "Куда сохранять";
    static final String BACKUP_DEST_SAVED = "В «Избранное» Telegram";
    static final String BACKUP_DEST_FOLDER = "В папку на телефоне";
    static final String BACKUP_SCHED = "Расписание";
    static final String BACKUP_SCHED_DAILY = "Каждый день";
    static final String BACKUP_SCHED_WEEKLY = "Раз в неделю";
    static final String BACKUP_SCHED_MONTHLY = "Раз в месяц";
    static final String BACKUP_SCHED_OFF = "Вручную";
    static final String BACKUP_WIFI_ONLY = "Только по Wi-Fi";
    static final String BACKUP_CHARGING_ONLY = "Только на зарядке";
    static final String BACKUP_MEDIA_HEADER = "Медиафайлы в копии";
    static final String BACKUP_POLICY_EMBED = "Сохранять файл";
    static final String BACKUP_POLICY_LINK = "Только ссылка";
    static final String BACKUP_POLICY_SKIP = "Не сохранять";
    static final String BACKUP_SHOW_CODE = "Показать код от копии";
    static final String BACKUP_ROTATE_CODE = "Сменить код от копии";
    static final String BACKUP_RESTORE = "Восстановить из копии";
    static final String BACKUP_CREATE_FIRST = "Создать первую копию";
    static final String BACKUP_DONE = "Копия создана (%d сообщ.)";
    static final String BACKUP_ERR_WRONG_CODE = "Код от копии не подходит. Проверьте 30 цифр.";
    static final String BACKUP_ERR_CORRUPTED = "Файл копии повреждён или скачан не полностью.";
    static final String BACKUP_ERR_WRONG_ACCOUNT = "Эта копия создана для другого аккаунта Telegram.";
    static final String BACKUP_ERR_INCOMPLETE = "Не хватает частей многотомной копии.";
    static final String BACKUP_ERR_UNSUPPORTED = "Копия создана более новой версией Spidergram — обновите приложение.";

    // ---- updates (Telegram settings)

    static final String CHECK_UPDATES = "Обновления Spidergram";
    static final String UPDATE_LATEST = "У вас последняя версия Spidergram";
    static final String UPDATE_FAILED = "Не удалось связаться с GitHub, попробуйте позже";
    static final String UPDATE_UNAVAILABLE = "В этой сборке обновления не поддерживаются";

    static final String CANCEL = "Отмена";
    static final String UNDO = "Вернуть";
    static final String OK = "Готово";
    static final String CONTINUE = "Продолжить";

    static final String MEDIA_MISMATCH = "⚠️ Spidergram: вложение не совпадает со своим зашифрованным описанием и не показано";
    static final String RELAY_STORAGE_FULL = "Spidergram: хранилище запасного канала заполнено файлами последнего часа, этот не отправлен. Место освободится само, попробуйте позже или отправьте его с Telegram";
    static final String QUOTE_LEFT_OUT = "Spidergram: цитата из зашифрованного сообщения не отправлена, потому что этот чат не шифруется";
    /** At the end of what builds before this one show in place of a poll or a checklist. */
    static final String POLL_NEEDS_UPDATE = "Чтобы голосовать, обновите Spidergram";
    static final String LIST_NEEDS_UPDATE = "Чтобы отмечать пункты, обновите Spidergram";
    static final String POLL_NAMES = "Опрос и голоса зашифрованы, результаты считают телефоны участников. Поэтому и в анонимном опросе их телефоны технически знают, кто за что проголосовал.";
    static final String REPEATED = "⚠️ Spidergram: повтор, это сообщение уже приходило раньше";
    static final String CALL_NO_KEY = "🔒 Зашифровано, ключа к этому сообщению пока нет";

    // ---- Release B (v2): badges, upgrade status, code notice, admin 30d transfer

    static final String V2_UNAVAILABLE = "🔒 Сообщение недоступно на этом устройстве";
    static final String V2_WAITING_KEY = "🔒 Ожидание ключа шифрования…";
    static final String V2_AUTHOR_UNVERIFIED = "⚠ Автор не подтверждён";
    static final String BADGE_LEGACY_FORMAT = "старый формат";
    static final String BADGE_ADMIN_TRANSFERRED = "передано админом";
    static final String BADGE_UNVERIFIED_AUTHOR = "автор не подтверждён";

    static final String V2_CODE_UPDATED_NOTICE = "Код устройства обновился, прежние сверки сохранены.";
    static final String V2_ACTIVE_TITLE = "Усиленная защита включена";
    static final String V2_ACTIVE_SUB = "ключи обновляются сами · %d %s";
    static final String V2_UPGRADE_WAITING_HEADER = "Ждём обновления для усиленной защиты";
    static final String V2_UPGRADE_WAITING_DEVICE = "%1$s (код %2$s) — старая версия";
    static final String V2_UPGRADE_WAITING_NO_KEY = "%1$s (код %2$s) — ещё не выходил на связь";
    static final String V2_UPGRADE_WAITING_SILENT = "%1$s (код %2$s) — молчит %3$d дн.";
    static final String V2_UPGRADE_WAITING_INFO = "Пока эти устройства не обновятся или не будут отключены, чат работает в прежнем режиме.";
    static final String V2_UPGRADE_DISABLE_BTN = "Отключить";
    static final String V2_UPGRADE_DISABLE_TITLE = "Отключить молчащее устройство?";
    static final String V2_UPGRADE_DISABLE_CONFIRM = "Устройство %1$s (код %2$s) молчит больше 10 дней. Отключить его, чтобы чат перешёл на усиленную защиту?";
    static final String V2_UPGRADE_DISABLED_DONE = "Устройство отключено";
    static final String V2_UPGRADE_READY_DAYS = "Все устройства готовы. Усиленная защита включится через %d дн. — успейте сделать резервную копию.";
    static final String V2_UPGRADE_READY_SOON = "Все устройства готовы. Усиленная защита включится совсем скоро.";
    static final String LEGACY_V1_PEER_UPDATE = "🔒 Собеседник использует старую версию Spidergram. Чтобы включить шифрование, ему нужно обновить приложение.";

    static final String ADMIN_HISTORY_BTN = "Отдать историю за 30 дней";
    static final String ADMIN_HISTORY_TITLE = "Отдать историю за 30 дней?";
    static final String ADMIN_HISTORY_CONFIRM = "Устройство %1$s (код %2$s) получит сообщения за последние 30 дней (кроме исчезающих). В чате появится строка о передаче истории, её увидят все участники.";
    static final String ADMIN_HISTORY_SENT = "История за 30 дней отправлена в чат для этого устройства";
    static final String ADMIN_HISTORY_FAILED = "Не удалось подготовить историю за 30 дней";
    static final String ADMIN_HISTORY_EMPTY = "За последние 30 дней нет сохранённых сообщений для передачи";
    static final String ADMIN_HISTORY_LINE = "🔑 Spidergram: %1$s передал(а) историю за 30 дней для %2$s (%3$s)";
    static final String ADMIN_HISTORY_IMPORTED = "Получена история чата за 30 дней (%d сообщ.)";

    static final String CONTROL_KEYS_V2 = "🔑 Spidergram: ключ чата обновлён";
    static final String CONTROL_KEYS_V2_MEMBERS = "🔑 Spidergram: обновлён список устройств чата";
    static final String LATER_IN_GROUP = "Если до отправки кого-то исключат из чата, а ваше устройство не выйдет в сеть, исключённый сможет прочитать это сообщение";
    static final String SOMEBODY = "Пользователь";
    static final String LATER_ON_SERVER = "на сервере";
    static final String LATER_WAITS = "ждёт отправки на сервер";
    static final String LATER_OLD_THERE = "на сервере прежний вариант";
    static final String LATER_FAR = "на сервер – за 25 дней до срока";
    static final String LATER_REFUSED = "сервер не принимает, уйдёт через Telegram";
    static final String LATER_NOWHERE = "НЕ поставлено";
    static final String LATER_OLD_KEY = "на сервере, старый ключ";
    static final String LATER_CANCELLING = "отменяется…, ещё может уйти";
    static final String LATER_CANCELLING_TELEGRAM = "в Telegram ещё не отменено";
    static final String LATER_TOO_LATE = "Отложенное сообщение уже ушло, отменить его не успели. Его можно удалить в чате";
    static final String LATER_OLD_TEXT = "Правка не успела: отложенное сообщение ушло с прежним текстом. Его можно изменить в чате";
    static final String LATER_NO_NUMBER = "Telegram это сообщение ещё не принял. Попробуйте, когда он будет на связи";
    static final String LATER_LOGOUT = "\n\nОтложенных сообщений, которые ждут на сервере Spidergram: %d. Они уйдут в срок и после выхода, а отменить или изменить их с этого устройства будет уже нельзя. Лишние отмените до выхода.";
    static final String V2_SCHEDULED_TOO_FAR = "Spidergram: отложенное сообщение дольше 25 дней может не открыться у получателей";
    // ---- what Telegram gives only with Premium, passed on between Spidergram phones ----

    static final String NOTES_FIRST = "Это видят те, у кого есть Spidergram. Telegram об этом не узнает";
    static final String NOTES_ALONE = "У собеседника нет Spidergram, поэтому это видите только вы";
    static final String NOTES_LATER = "Отложенные сообщения уходят без премиум-эмодзи и премиум-эффектов";
    static final String WALL_ALONE = "У собеседника нет Spidergram. Он увидит сообщение об обоях и сможет поставить их сам";
    static final String WALL_PLAIN_TITLE = "Картинку увидит Telegram";
    static final String WALL_PLAIN = "Обои не шифруются: Telegram хранит их у себя, а в чате появится сообщение с этой картинкой.";
    static final String WALL_PLAIN_YES = "Поставить";

    static final String CIRCLE = "Премиум для своих";
    static final String CIRCLE_INFO = "Премиум-реакции, эмодзи и эффекты в сообщениях, статус, цвета имени и обои для обоих без подписки Telegram Premium. Их видят только те, у кого есть Spidergram, а Telegram о них не узнаёт.\n\n"
            + "Всё это передаёт сервер Spidergram. Он знает, что этот аккаунт пользуется Spidergram, и хранит его статус и цвета. Реакции и эмодзи к сообщению расшифрует только тот, у кого есть это сообщение.\n\n"
            + "Если выключить, телефон больше ничего из этого не отправляет и не принимает. Эмодзи и эффекты в сообщениях, которые уже пришли, остаются.";
    static final String CIRCLE_WAITING = "Подключение ещё не закончено: нужна связь с Telegram и с сервером Spidergram. Дальше всё произойдёт само.";
    static final String CIRCLE_LOOK = "Как вас видят в Spidergram";
    static final String CIRCLE_LOOK_INFO = "Статус и цвета видны рядом с вашим именем в чатах, списках и профиле. В других приложениях Telegram ничего не меняется.";
    static final String LOOK_FIRST = "Статус и цвета видят те, у кого есть Spidergram. Telegram об этом не узнает";
    static final String STATUS = "Статус рядом с именем";
    static final String STATUS_OURS = "Такой статус видят только те, у кого есть Spidergram";

    static final String INLINE_OFF = "Spidergram: бот и Telegram получали бы каждую букву запроса, поэтому в зашифрованном чате поиск через @ботов выключен. Гифки есть в панели эмодзи, на вкладке GIF";
    static final String REUPLOAD_FAILED = "Spidergram: не удалось скачать файл, чтобы отправить его зашифрованным. Попробуйте ещё раз";

    static final String OPENLY_TITLE = "Это нельзя зашифровать";
    static final String OPENLY_SEND = "Отправить открыто";
    private static final String OPENLY_END = " Отправить без шифрования? Telegram сможет это прочитать. Замок чата не изменится, всё остальное пойдёт зашифрованным.";
    static final String FORWARD_STOPPED = "Spidergram: пересылка остановлена, остальные сообщения не отправлены";

    /** The question before something without an encrypted form goes readable. */
    static String openly(String reason) {
        String what = "Такое сообщение не шифруется.";
        if ("inline".equals(reason)) {
            what = "Ответы инлайн-ботов не шифруются.";
        } else if ("ephemeral".equals(reason)) {
            what = "Эфемерные сообщения ботам не шифруются.";
        } else if ("poll".equals(reason)) {
            what = "Этот опрос создан без шифрования, новый вариант тоже уйдёт открытым.";
        } else if ("todo".equals(reason)) {
            what = "Этот список создан без шифрования, изменения тоже уйдут открытыми.";
        } else if ("board_long".equals(reason)) {
            what = "В зашифрованном виде столько текста не помещается.";
        } else if ("live_location".equals(reason)) {
            what = "Трансляция геопозиции не шифруется.";
        } else if ("rich".equals(reason)) {
            what = "Фото, файлы и карты внутри оформленного текста не шифруются.";
        } else if ("quick_reply".equals(reason)) {
            what = "Быстрые ответы не шифруются.";
        }
        return what + OPENLY_END;
    }

    /** The same for a forward: how many of them have no encrypted form. */
    static String openlyForward(int count, int all) {
        return (all == 1 ? "Это сообщение нельзя зашифровать." : "Нельзя зашифровать: " + count + " из " + all + ".")
                + (all == 1 || count == all ? " Отправить без шифрования? Telegram сможет это прочитать. Замок чата не изменится."
                : " Отправить эти сообщения без шифрования? Telegram сможет их прочитать. Остальные уйдут зашифрованными.");
    }

    static String blocked(String reason) {
        if ("media".equals(reason)) {
            return "Spidergram: этот тип вложения (игра, файл по ссылке) нельзя зашифровать, сообщение не отправлено";
        } else if ("media_plain".equals(reason)) {
            return "Spidergram: файл не был зашифрован при загрузке, сообщение не отправлено. Отправьте его ещё раз";
        } else if ("forward_key".equals(reason)) {
            return "Spidergram: на этом телефоне больше нет ключей чата, откуда сообщение, поэтому зашифровать пересылку нечем. Сообщение не отправлено";
        } else if ("relay_media".equals(reason)) {
            return "Spidergram: у сообщения, которое ушло запасным каналом, можно изменить текст, но не файл. Отправьте новый файл отдельно";
        } else if ("forward".equals(reason)) {
            return "Spidergram: в зашифрованный чат сообщение пересылается с телефона, а не с сервера. Перешлите его ещё раз";
        } else if ("live_location".equals(reason)) {
            return "Spidergram: трансляцию геопозиции нельзя зашифровать, отправьте обычную геометку";
        } else if ("spider_elsewhere".equals(reason)) {
            return "Spidergram: это зашифрованное вложение из другого чата, здесь его не прочитают. Сохраните файл и отправьте заново";
        } else if ("later_over".equals(reason)) {
            return "Spidergram: это отложенное сообщение уже ушло или отменено, второй раз оно не отправлено";
        } else if ("too_long_caption".equals(reason)) {
            return "Spidergram: подпись не помещается рядом с ключом файла, сократите её";
        } else if ("rich".equals(reason)) {
            return "Spidergram: фото, файлы и карты внутри оформленного текста зашифровать нельзя. Отправьте их отдельным сообщением";
        } else if ("inline".equals(reason)) {
            return "Spidergram: ответы инлайн-ботов не шифруются, сообщение не отправлено";
        } else if ("ephemeral".equals(reason)) {
            return "Spidergram: эфемерные сообщения ботам не шифруются, сообщение не отправлено";
        } else if ("poll".equals(reason)) {
            return "Spidergram: этот опрос создан без шифрования, новый вариант ушёл бы открытым текстом. Действие отменено";
        } else if ("board_media".equals(reason)) {
            return "Spidergram: в зашифрованном чате опрос отправляется без фото и файлов. Уберите вложения или пришлите их отдельно";
        } else if ("board_quiz".equals(reason)) {
            return "Spidergram: правильного ответа этой викторины на телефоне нет, поэтому отправить её нельзя. Создайте её заново";
        } else if ("board_long".equals(reason)) {
            return "Spidergram: в зашифрованном виде столько текста не помещается. Сократите пункты или разделите их на два сообщения";
        } else if ("board_key".equals(reason)) {
            return "Spidergram: на этом телефоне нет ключа чата, откуда этот опрос или список, поэтому изменить в нём ничего нельзя";
        } else if ("quick_reply".equals(reason)) {
            return "Spidergram: быстрые ответы не шифруются, отправьте обычным сообщением";
        } else if ("ai".equals(reason)) {
            return "Spidergram: ИИ Telegram читает текст на своих серверах, поэтому в зашифрованном чате он выключен";
        } else if ("translate".equals(reason)) {
            return "Spidergram: переводят серверы Telegram, поэтому в зашифрованном чате перевод выключен";
        } else if ("inline_search".equals(reason)) {
            return INLINE_OFF;
        } else if ("call".equals(reason)) {
            return "Spidergram: сообщение не удалось зашифровать, оно не отправлено. Напишите покороче или в сам чат";
        } else if ("no_key".equals(reason)) {
            return "Spidergram: ключ этого чата ещё не пришёл, поэтому сообщение не отправлено. Чтобы отправить его без шифрования, откройте чат и повторите отправку";
        } else if ("nobody".equals(reason)) {
            return "Spidergram: в этом чате нет подтверждённых устройств, шифровать не для кого. Откройте «Защиту чата» и подтвердите устройство";
        } else if ("storage".equals(reason)) {
            return "Spidergram: ключи на этом телефоне сейчас не читаются, сообщение не отправлено. Повторите чуть позже";
        } else if ("member_check".equals(reason)) {
            return "Spidergram: проверяем, кто сейчас в группе. Сообщение отправится само, как только Telegram ответит";
        } else if ("keys_pending".equals(reason)) {
            return "Spidergram: обновляем ключ чата, сообщение отправится автоматически через пару секунд";
        } else if ("todo".equals(reason)) {
            return "Spidergram: этот список создан без шифрования, изменения ушли бы открытым текстом. Действие отменено";
        } else if ("folder".equals(reason)) {
            return "Spidergram: эта папка есть только на вашем телефоне, Telegram о ней не знает. Поделиться можно папкой из первых десяти";
        } else if ("too_long".equals(reason)) {
            return "Spidergram: в зашифрованном виде текст не помещается, сократите его или уберите часть форматирования";
        }
        return "Spidergram: не удалось зашифровать, сообщение не отправлено";
    }
}
