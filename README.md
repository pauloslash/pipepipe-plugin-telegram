# Telegram plugin for PipePipe

Watch the videos of your Telegram chats, channels and groups in [PipePipe](https://github.com/InfinityLoop1308/PipePipe), without any other app.

- Talks to Telegram directly with TDLib (1.8.70). The library (~8 MB) is downloaded once for the device ABI from this repository's `tdlib-1.8.70` release and checked against a pinned SHA-256.
- Login by QR code (scan it with Telegram on your phone) or by phone number, code and two-step password in the plugin settings.
- Chats of the side menu ("Chats no menu", or "Escolher chats do menu da lista"): each one a list of its videos. With "Mostrar Chats e Recentes no menu" off, only those chats can be reached (search included).
- Optional password for the plugin settings ("Senha das configurações", none by default): asked every time they open.
- Needs your own `api_id` and `api_hash` from https://my.telegram.org (API development tools).
- Videos are streamed through a small server on 127.0.0.1 inside the app, with seeking. The host must allow cleartext HTTP to 127.0.0.1 (the PipePipe fork does).
- Android 8.0 or newer.

Install: in PipePipe, Settings → Plugins → Add repository: `https://raw.githubusercontent.com/pauloslash/pipepipe-plugins/main/index.json`.

License: GPL-3.0.
