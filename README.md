# Telegram plugin for PipePipe

Watch the videos of your Telegram chats, channels and groups in [PipePipe](https://github.com/InfinityLoop1308/PipePipe), without any other app.

- Talks to Telegram directly with TDLib (1.8.70). The library (~8 MB) is downloaded once for the device ABI from this repository's `tdlib-1.8.70` release and checked against a pinned SHA-256.
- Login by QR code (scan it with Telegram on your phone) or by phone number, code and two-step password in the plugin settings.
- Chats of the side menu ("Chats no menu", or "Escolher chats do menu da lista"): each one a list of its videos. With "Mostrar Chats e Recentes no menu" off, only those chats can be reached (search included).
- Optional password for the plugin settings ("Senha das configurações", none by default): asked every time they open.
- Needs your own `api_id` and `api_hash` from https://my.telegram.org (API development tools).
- Videos are streamed through a small server on 127.0.0.1 inside the app, with seeking. Like a normal stream, only a window of 48 MB in front of the player is downloaded (not the whole file), and the video is deleted when another one starts or 5 minutes after it stopped. The host must allow cleartext HTTP to 127.0.0.1 (the PipePipe fork does).
- Storage: downloaded files (videos, thumbnails, photos), the saved chat lists and the log live in the app **cache** (Android's "Clear cache" empties it, the login stays); only the login/chat database and TDLib stay in the app data. "Limite do cache (MB)" (500 by default) trims the cache at sign-in; "Armazenamento: ver e limpar" shows the space of each chat and clears the checked chats or everything.
- "Apagar todos os dados (restaurar padrão)": a factory reset (uninstalling the plugin keeps its data). Signs out of Telegram on this device, deletes the database, TDLib, the cache and every setting, then restarts PipePipe; asked twice.
- Chat lists are saved: the next time a chat opens only the new messages are read (the whole chat again every "Releitura completa dos chats (horas)", 5 by default; 0 = always the whole chat), and the three searches (videos, video files, photos) run together.
- Android 8.0 or newer.

Install: in PipePipe, Settings → Plugins → Add repository: `https://raw.githubusercontent.com/pauloslash/pipepipe-plugins/main/index.json`.

License: GPL-3.0.
