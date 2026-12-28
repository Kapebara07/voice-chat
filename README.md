# Voice chat

Голосовой чат для сетевой игры в Mindustry (v146 и v154+), Windows и Linux.

- Удерживайте **~ (Ё)**, чтобы говорить. Кнопка меняется в «Настройки → Голосовой чат».
- **Общий канал** слышат все игроки сервера с этим модом. Он работает, даже если у хоста мода нет.
- **Частный канал** слышат только игроки с одинаковым кодом.
- Услышат только игроки, у которых тоже стоит этот мод.
- Выбор микрофона и наушников, проверка голоса, шумоподавление, включение по голосу, громкость по расстоянию.
- Тихий голос сам становится громче. Порог настраивается или выключается.
- Любого игрока можно заглушить или скрыть от него свой голос.

## Приватность

- Если мод есть у хоста, голос идёт через хоста.
- Если нет, общий канал идёт через публичные MQTT-серверы в зашифрованном виде. IP игрокам не показывается, но канал открытый: ключ получается из адреса сервера.
- В частном канале игроки соединяются напрямую, а если роутер мешает — через те же серверы с шифрованием по коду. Игроки с одним кодом могут узнать IP друг друга. Давайте код только друзьям.

## In English

Voice chat for Mindustry multiplayer. Hold **~** to talk. Only players who have this mod can hear you. The public channel works even when the host lacks the mod; it is open to anyone who knows the server address. The private channel uses a shared code, and its members connect directly and can learn each other's IP.

## Libraries

[RNNoise](https://github.com/xiph/rnnoise), [miniaudio](https://github.com/mackron/miniaudio), [Concentus](https://github.com/lostromb/concentus). Licenses are in `licenses`.
