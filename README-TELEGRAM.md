# Telegram Android AI Developer (Multi-Project)

Satu bot Telegram mengelola beberapa repository Android milik akun GitHub `midasoversea`. Cloudflare Worker menjadi webhook dan project registry. GitHub Actions pada repository controller menjalankan Gemini CLI, Gradle tests, dan APK build terhadap repository yang dipilih.

## Perintah Telegram

- `/start` atau `/help`
- `/projects` - daftar proyek terdaftar dan proyek aktif
- `/add nama-repository | branch` - daftarkan repository yang sudah ada, misalnya `/add Whats-Krdrx | openclaw/archive-v6-migration`
- `/new nama-proyek | deskripsi` - buat repository Android privat baru dan scaffold Kotlin/Compose
- `/use nama-repository` - pilih proyek aktif
- `/ask pertanyaan`
- `/analyze instruksi`
- `/fix permintaan perubahan` - membuat branch terpisah dan draft PR
- `/test`
- `/build`
- `/status` - status workflow controller terakhir

Perintah coding tidak melakukan merge otomatis. Tinjau setiap diff dan hasil tes sebelum merge.

## Arsitektur

1. Telegram mengirim update ke Cloudflare Worker.
2. Worker memeriksa webhook secret, private chat, dan Telegram User ID.
3. Cloudflare KV menyimpan daftar proyek serta proyek aktif per Telegram User ID.
4. Worker membuat repository baru melalui GitHub REST API jika menerima `/new`.
5. Worker mengirim `repository_dispatch` ke repository controller ini, dengan nama repository target dan branch.
6. GitHub Actions mengambil source repository target menggunakan `PROJECTS_GITHUB_TOKEN`.
7. Gemini CLI menganalisis atau mengubah source. Gradle menjalankan unit tests/build.
8. Perubahan dari `/fix` didorong ke branch terpisah dan dibuatkan draft pull request.

GitHub mensyaratkan workflow `repository_dispatch` tersedia pada default branch repository controller. Karena itu, PR ini harus ditinjau dan digabung ke `main` sebelum webhook digunakan.

## 1. GitHub Actions secrets dan variables

Di repository controller `midasoversea/Whats-Krdrx`, buka Settings > Secrets and variables > Actions.

Tambahkan **Repository secrets**:

- `PROJECTS_GITHUB_TOKEN`: fine-grained personal access token milik akun Anda.
- `GEMINI_API_KEY`: API key dari Google AI Studio.
- `TELEGRAM_BOT_TOKEN`: token bot dari BotFather.

Tambahkan **Repository variable**:

- `GEMINI_MODEL`: nama model Gemini yang benar-benar tersedia untuk API key Anda. Jangan mengandalkan nama model default dari contoh lama; periksa model yang tersedia di Google AI Studio.

Konfigurasi `PROJECTS_GITHUB_TOKEN`:
- Resource owner: `midasoversea`.
- Repository access: All repositories, agar repository baru ikut dapat diakses.
- Repository permissions: Repository creation: write; Contents: read and write; Pull requests: read and write; Actions: read.
- Token yang sama dipasang di Cloudflare sebagai `GITHUB_DISPATCH_TOKEN`.

Jangan menaruh token di source code, chat, atau file README. Jika token pernah terekspos, cabut dan buat token baru.

Di Settings > Actions > General, aktifkan izin workflow untuk membuat pull request jika pengaturan repository memblokirnya.

## 2. Cloudflare Worker

1. Buka Cloudflare Dashboard > Workers & Pages.
2. Buat Worker baru. Gunakan online editor.
3. Salin seluruh isi `telegram-worker/src/index.js` dari branch PR ini.
4. Deploy Worker.
5. Buat KV namespace, misalnya `TELEGRAM_PROJECTS`.
6. Pada Worker Settings > Bindings, tambahkan KV Namespace binding:
   - Variable name: `PROJECTS`
   - KV namespace: `TELEGRAM_PROJECTS`
7. Tambahkan plain-text variables:
   - `GITHUB_OWNER` = `midasoversea`
   - `GITHUB_REPO` = `Whats-Krdrx`
8. Tambahkan encrypted secrets:
   - `TELEGRAM_BOT_TOKEN`
   - `TELEGRAM_WEBHOOK_SECRET`
   - `AUTHORIZED_TELEGRAM_USER_ID`
   - `GITHUB_DISPATCH_TOKEN`

`GITHUB_DISPATCH_TOKEN` harus sama dengan `PROJECTS_GITHUB_TOKEN`. Jangan gunakan token dengan akses lebih luas dari yang diperlukan.

## 3. Telegram webhook

1. Buat bot melalui `@BotFather` dengan perintah `/newbot`.
2. Simpan bot token sebagai secret di GitHub dan Cloudflare.
3. Ambil numeric Telegram User ID Anda dari sumber tepercaya.
4. Deploy Worker dan salin URL Worker.
5. Buka URL Worker di browser, lalu tambahkan akhiran `/register`, misalnya `https://nama-worker.username.workers.dev/register`. Worker akan mendaftarkan dirinya ke Telegram menggunakan bot token dan webhook secret yang tersimpan sebagai encrypted secrets.
6. Respons `webhook_registered: true` menandakan Telegram menerima pendaftaran webhook.
7. Jangan membagikan URL atau nilai secret kepada orang lain.

## 4. Daftarkan proyek lama

Setelah Worker aktif, kirim perintah berikut satu per satu. Sesuaikan nama branch bila berbeda:

```
/add Whats-Krdrx | openclaw/archive-v6-migration
/add widget_jam_kalender_krdrx | main
/add ChargingMonitor | main
/projects
```

Nama repository harus sesuai dengan repository yang ada di akun GitHub Anda. Jika nama atau branch berbeda, gunakan nilai sebenarnya. Proyek aktif dapat diganti dengan `/use nama-repository`.

## 5. Buat proyek Android baru

Contoh:

```
/new aplikasi-catatan | Aplikasi catatan sederhana dengan Kotlin dan Jetpack Compose
```

Worker membuat repository privat dan mengisi struktur dasar Gradle Kotlin DSL, manifest, dan MainActivity Compose. Proyek otomatis menjadi proyek aktif.

## Batasan dan status validasi

- PR ini belum dideploy ke Cloudflare.
- Belum ada token, KV binding, webhook, atau GitHub Actions secret yang dikonfigurasi.
- Belum ada workflow yang dijalankan. Kode Worker dan workflow perlu diuji setelah konfigurasi.
- Build proyek baru memakai versi Android Gradle Plugin, Kotlin, Android SDK, dan dependency yang ditulis pada scaffold. Versi dependency perlu diverifikasi melalui build pertama.
- Gemini model harus ditentukan lewat `GEMINI_MODEL` sesuai akses API key Anda.
- `/status` menampilkan workflow controller terbaru, bukan riwayat lengkap tiap proyek.
- Worker ini dirancang untuk satu pemilik Telegram yang diizinkan. Registry dipisahkan berdasarkan Telegram User ID.
- Perintah `/new` membuat repository privat. Token harus mempunyai izin pembuatan repository dan akses ke seluruh repository target.

