# ByeByeDPI × TG Lab

Независимая модификация [ByeByeDPI x tg](https://github.com/EwenLoy/ByeByeDPI-x-tg) для Android с генератором стратегий. Не официальная сборка исходного проекта.

*[English below](#english)*

## Что добавлено

Рядом с кнопкой «Подбор» появилась кнопка «Генератор». Обычный подбор, VPN и прокси, настройки, списки и функции Telegram работают как в исходном приложении.

- Генератор берёт текущую стратегию, создаёт новые варианты и сравнивает их на одинаковых проверках. Root и облачные сервисы не нужны.
- Проверка начинается только после нажатия «Начать». Приложение не запускает её само.
- Для YouTube можно сохранить настройки Instagram: новые правила касаются только соединений с YouTube, исходная команда остаётся без изменений.
- Лучший вариант повторно сравнивается с текущей стратегией. Если выигрыш не подтвердился, приложение советует ничего не менять.
- Стратегия меняется только по кнопке «Применить», предыдущую можно вернуть.

**Чего проверка не доказывает.** Без ссылки на медиафайл проверяется только доступность видеосерверов. Запуск роликов проверьте в приложении YouTube. Работа UDP (QUIC) не проверяется.

## Установка

1. Скачайте файл `…-universal.apk` со страницы [Releases](https://github.com/torintheone/ByeByeDPI-x-TG-Lab/releases) и установите его. Нужен Android 5.0 или новее.
2. Приложение ставится рядом с исходным. Одновременно включайте только одно из них.
3. Чтобы перенести настройки, экспортируйте их в исходном приложении и импортируйте здесь: «Настройки» → меню → «Импорт настроек».

В Komi Store или GitHub Store найдите `ByeByeDPI-x-TG-Lab` или откройте адрес `https://github.com/torintheone/ByeByeDPI-x-TG-Lab`.

## Как пользоваться генератором

1. На главном экране нажмите «Генератор». Кнопка видна, когда в настройках включена командная строка (она включена по умолчанию).
2. Выберите цель и нажмите «Начать». Подключение на время проверки остановится и потом восстановится.
3. Не переключайтесь между Wi-Fi и мобильной сетью: при смене сети проверка прервётся.
4. Нажмите «Применить» у понравившегося варианта, откройте YouTube и проверьте несколько роликов.
5. Если стало хуже, нажмите «Вернуть предыдущую стратегию».

## Сборка

Нужны JDK 17 и Android SDK.

```bash
git clone --recursive https://github.com/torintheone/ByeByeDPI-x-TG-Lab
cd ByeByeDPI-x-TG-Lab
./gradlew testDebugUnitTest assembleDebug
```

Версия базы, подмодулей и инструментов записана в [UPSTREAM.md](UPSTREAM.md), порядок выпуска — в [docs/RELEASING.md](docs/RELEASING.md), проверка на телефоне — в [docs/TESTING.md](docs/TESTING.md).

## Авторы и лицензия

GPL-3.0-or-later, см. [LICENSE](LICENSE) и [NOTICE](NOTICE). Основа: [EwenLoy/ByeByeDPI-x-tg](https://github.com/EwenLoy/ByeByeDPI-x-tg), [romanvht/ByeByeDPI](https://github.com/romanvht/ByeByeDPI), [hufrea/byedpi](https://github.com/hufrea/byedpi), [heiher/hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel), [Flowseal/tg-ws-proxy](https://github.com/Flowseal/tg-ws-proxy). [Описание исходного проекта](docs/README-ByeByeDPI-x-tg.md).

---

## English

An independent modification of [ByeByeDPI x tg](https://github.com/EwenLoy/ByeByeDPI-x-tg) for Android with a strategy generator. It is not an official build of the original project.

The **Generator** button next to **Test** creates variants of your current strategy and compares them with the same checks. It runs on the device, without root or cloud services, and only after you tap **Start**. Rules for YouTube can be changed while the original command keeps serving Instagram and other sites. A strategy changes only when you tap **Apply**, and you can return to the previous one.

Without a link to a media file only the reachability of video servers is checked. Check playback in the YouTube app. UDP (QUIC) is not tested.

**Install:** download `…-universal.apk` from [Releases](https://github.com/torintheone/ByeByeDPI-x-TG-Lab/releases) (Android 5.0 or newer). It installs next to the original app; turn on only one of them at a time. Settings can be moved with export and import.
