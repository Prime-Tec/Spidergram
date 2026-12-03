# Spidergram

Неофициальный клиент Telegram для Android: официальный исходный код [DrKLO/Telegram](https://github.com/DrKLO/Telegram)
плюс сквозное шифрование для выбранных групп. Участники со Spidergram и ключом читают переписку как обычно, у всех остальных
(и на серверах Telegram) вместо текста лежит `🔒` и шифротекст.

*An unofficial Telegram client: the official Android sources plus end-to-end encryption of chosen group chats.
Not affiliated with Telegram.*

## Что изменено

Весь дифф с оригиналом: [DrKLO/Telegram...Prime-Tec/Spidergram](https://github.com/DrKLO/Telegram/compare/master...Prime-Tec:Spidergram:master).
Новый код лежит в одном пакете [`org.telegram.messenger.spidergram`](TMessagesProj/src/main/java/org/telegram/messenger/spidergram);
в остальных файлах только точечные вызовы в него:

| Файл | Зачем |
|---|---|
| `tgnet/ConnectionsManager.java` | перед отправкой запроса в зашифрованный чат текст и подписи заменяются шифротекстом; то, что зашифровать нельзя, не отправляется |
| `tgnet/TLRPC.java` | входящие сообщения и черновики расшифровываются сразу при чтении из сети или кэша |
| `ui/ChatActivity.java` | пункт меню «Шифрование Spidergram»; без превью ссылок в зашифрованном чате |
| `ui/Components/ChatActivityEnterView.java` | подсказка в поле ввода, безопасная длина сообщения |
| `messenger/SendMessagesHelper.java` | форматирование своего сообщения не теряется после отправки; загрузки для зашифрованного чата помечаются для шифрования, стикеры и гифки перезаливаются |
| `messenger/FileUploadOperation.java` | файл для зашифрованного чата шифруется по кускам прямо при загрузке |
| `messenger/FileLoadOperation.java` | зашифрованное вложение скачивается целиком, проверяется и расшифровывается, плеер не читает его до этого |
| `messenger/ImageLoader.java`, `MessageObject.java` | без потокового воспроизведения зашифрованных видео, гифок и кружков |
| `ui/Cells/ChatMessageCell.java` | превью карты для зашифрованной геометки не запрашивается у сервера |
| `BuildVars.java`, `build.gradle`, иконка, название | свой api_id, имя пакета `app.spidergram`, без обновлений до официального APK |

## Шифрование

Примитивы те же, что в мессенджере Styx: AES-256-GCM-SIV (RFC 8452) и HKDF-SHA256 из Bouncy Castle. Шифротекст привязан
к чату и отправителю (AAD), так что его нельзя перенести в другой чат или выдать за чужое сообщение. Формат описан в
[`SpiderCodec.java`](TMessagesProj/src/main/java/org/telegram/messenger/spidergram/SpiderCodec.java).

### Автоматический обмен ключами

Ключ группы раздаётся сам ([`SpiderAuto.java`](TMessagesProj/src/main/java/org/telegram/messenger/spidergram/SpiderAuto.java),
формат в [`SpiderControl.java`](TMessagesProj/src/main/java/org/telegram/messenger/spidergram/SpiderControl.java)):

1. У каждого устройства своя личность: Ed25519 (подпись), X25519 и ML-KEM-768 (постквантовый KEM). Включив шифрование,
   устройство публикует в группе подписанный открытый ключ (ANNOUNCE).
2. Кто держит ключ группы, отвечает сообщением KEYS: ключ группы, зашифрованный для этого устройства гибридным KEM
   (X25519 + ML-KEM-768, в духе X-Wing; чтобы его вскрыть, надо сломать оба) и подписанный Ed25519.
3. Ключ группы меняется раз в неделю и после выхода участника; старые ключи хранятся, история читается.
4. Ключи устройств закрепляются при первой встрече (TOFU): другой ключ для известного устройства отвергается
   с предупреждением. Коды безопасности можно сверить лично — это закрывает и подмену ключей самим сервером.

### Вложения

Фото, видео, альбомы, голосовые, кружки, файлы, музыка, гифки и стикеры шифруются
([`SpiderFile.java`](TMessagesProj/src/main/java/org/telegram/messenger/spidergram/SpiderFile.java),
[`SpiderMedia.java`](TMessagesProj/src/main/java/org/telegram/messenger/spidergram/SpiderMedia.java)):

1. Для каждого файла новый случайный 256-битный ключ. Файл шифруется при загрузке кусками по 64 КиБ: AES-256-GCM,
   номер куска и флаг «последний» входят в nonce (конструкция STREAM), так что сервер не может переставить, выкинуть
   или обрезать куски. Размер дополняется нулями до ближайшей «ступеньки» (~5%), чтобы известный файл, например стикер
   из каталога, нельзя было узнать по точному размеру.
2. На сервер уходит безымянный документ `spidergram` (`application/octet-stream`) без превью. Ключ файла, тип медиа,
   атрибуты (размеры, длительность, волна голосового, имя файла), размытое превью и подпись идут в подписи,
   зашифрованной ключом группы, как обычное сообщение.
3. Получатель превращает сообщение обратно в фото, видео и т. д. Файл скачивается целиком, проверяется и
   расшифровывается, и только потом его видит плеер. Ключ файла хранится у медиа в базе приложения, запечатанный
   ключом группы, поэтому удаляется вместе с ним через 90 дней.
4. Стикеры и гифки из панели не отправляются ссылкой на копию на сервере: телефон перезаливает их зашифрованными.
   Геометка, место и контакт уходят зашифрованным текстом.
5. Тексты, таблицы, код и 3D-модели перед шифрованием сжимаются без потерь, если это экономит хотя бы десятую часть
   (фото, видео и офисные файлы уже сжаты). Каждый файл сжимается отдельно, целиком и до дополнения размера.

Открытыми остаются метаданные: кто, кому, когда, ответы, реакции, темы, примерный размер вложения и то, что это вложение.
Опросы, списки задач, трансляция геопозиции и превью ссылок в зашифрованный чат не отправляются вовсе.

### Как с обычными сообщениями

То, что у обычных сообщений делает сервер, для зашифрованных делает телефон:

- цитаты, отметки, ответы и автор пересланного лежат внутри шифротекста
  ([`SpiderExtras.java`](TMessagesProj/src/main/java/org/telegram/messenger/spidergram/SpiderExtras.java));
- сообщение из зашифрованного чата и в другом чате остаётся зашифрованным: ключом исходного чата, его прочитают те, кто
  в нём состоит ([`SpiderForward.java`](TMessagesProj/src/main/java/org/telegram/messenger/spidergram/SpiderForward.java));
- поиск и вкладки профиля («Медиа», «Файлы», «Ссылки»…) дополняются тем, что есть на телефоне
  ([`SpiderSearch.java`](TMessagesProj/src/main/java/org/telegram/messenger/spidergram/SpiderSearch.java),
  [`SpiderGallery.java`](TMessagesProj/src/main/java/org/telegram/messenger/spidergram/SpiderGallery.java));
- короткие тексты сжимаются по словарю до шифрования, каждое сообщение отдельно
  ([`SpiderPack.java`](TMessagesProj/src/main/java/org/telegram/messenger/spidergram/SpiderPack.java)).

Когда Telegram недоступен, сообщения, правки, реакции, отметки о прочтении и «печатает» идут через запасной канал
([`relay-yc`](relay-yc)): сервер видит только анонимные ящики и шифротекст.

## Сборка и проверка APK

APK собирает только [GitHub Actions](.github/workflows/spidergram.yml) из этого репозитория, и к каждой сборке
прикладывается подписанная аттестация происхождения (Sigstore). Проверить, что APK собран из этого кода:

```
gh attestation verify Spidergram-*.apk --repo Prime-Tec/Spidergram
```

Сертификат подписи APK (SHA-256): `90:FE:0A:51:99:78:F9:13:59:3C:E5:8E:7E:CE:1B:CE:11:60:67:A6:8B:39:B2:E4:76:59:81:96:65:0B:29:CE`

Ниже — исходный README Telegram.

---

## Telegram messenger for Android

[Telegram](https://telegram.org) is a messaging app with a focus on speed and security. It’s superfast, simple and free.
This repo contains the official source code for [Telegram App for Android](https://play.google.com/store/apps/details?id=org.telegram.messenger).

## Creating your Telegram Application

We welcome all developers to use our API and source code to create applications on our platform.
There are several things we require from **all developers** for the moment.

1. [**Obtain your own api_id**](https://core.telegram.org/api/obtaining_api_id) for your application.
2. Please **do not** use the name Telegram for your app — or make sure your users understand that it is unofficial.
3. Kindly **do not** use our standard logo (white paper plane in a blue circle) as your app's logo.
3. Please study our [**security guidelines**](https://core.telegram.org/mtproto/security_guidelines) and take good care of your users' data and privacy.
4. Please remember to publish **your** code too in order to comply with the licences.

### API, Protocol documentation

Telegram API manuals: https://core.telegram.org/api

MTproto protocol manuals: https://core.telegram.org/mtproto

### Compilation Guide

**Note**: In order to support [reproducible builds](https://core.telegram.org/reproducible-builds), this repo contains dummy release.keystore,  google-services.json and filled variables inside BuildVars.java. Before publishing your own APKs please make sure to replace all these files with your own.

You will require Android Studio 2025.1.4, Android NDK 27.2.12479018 and Android SDK 36.

1. Clone the Telegram source code with its submodules:
   ```bash
   git clone --recursive --shallow-submodules https://github.com/DrKLO/Telegram.git Telegram
   ```
   In case you forgot the `--recursive` flag, change to the `Telegram` directory and run:
   ```bash
   git submodule init && git submodule update --init --recursive --depth=1
   ```
2. Copy your release.keystore into TMessagesProj/config
3. Fill out RELEASE_KEY_PASSWORD, RELEASE_KEY_ALIAS, RELEASE_STORE_PASSWORD in gradle.properties to access your  release.keystore
4.  Go to https://console.firebase.google.com/, create two android apps with application IDs org.telegram.messenger and org.telegram.messenger.beta, turn on firebase messaging and download google-services.json, which should be copied to the same folder as TMessagesProj.
5. Open the project in the Studio (note that it should be opened, NOT imported).
6. Fill out values in TMessagesProj/src/main/java/org/telegram/messenger/BuildVars.java – there’s a link for each of the variables showing where and which data to obtain.
7. You are ready to compile Telegram.

### Localization

We moved all translations to https://translations.telegram.org/en/android/. Please use it.
