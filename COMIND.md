# CoMind

Личный Android-клиент Telegram на основе [Nagram](https://github.com/NextAlone/Nagram) (GPLv3),
который в свою очередь основан на Nekogram/NekoX и официальном Telegram для Android.

Планируемые возможности сверх Nagram: сохранение удалённых и изменённых сообщений,
журнал событий, запись звонков, локальная LLM (llama.cpp) и распознавание речи,
чат-ассистент с инструментами, рекомендации постов по интересам.

Сборка — GitHub Actions (`.github/workflows/build.yml`). Нужные секреты репозитория:
- `KEYSTORE_BASE64` — keystore подписи в base64;
- `LOCAL_PROPERTIES` — base64 от файла с `KEYSTORE_PASS`, `ALIAS_NAME`, `ALIAS_PASS`,
  `TELEGRAM_APP_ID`, `TELEGRAM_APP_HASH`.
