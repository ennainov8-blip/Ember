# Ember Browser (scaffold Android)

Prototipe browser ringan untuk Android: **core Rust (JNI) + layer Android WebView**. Terinspirasi dari Madify (browser Rust untuk Windows) — tapi bukan fork langsung, karena layer UI-nya ditulis ulang untuk Android.

## Status 0.3.13

Dukungan DASH MP4 non-DRM ditambahkan (0.3.12). Sejak 0.3.13, unduhan yang berhasil dan sudah tersimpan di `Download/Ember` publik tidak lagi menyisakan salinan kerja di folder internal Ember, termasuk salinan lama yang disapu saat aplikasi dibuka; segmen unduhan yang gagal atau dijeda tetap dipertahankan agar retry/resume bisa lanjut. Pengujian di perangkat tetap disarankan.

## Tampilan

- Abu dingin sebagai dasar, satu warna bara untuk hal yang sedang menyala. Terang, gelap, atau ikut sistem.
- Bara = tab: panas (aktif), hangat (terjaga di latar), dingin (tidur). Lihat `CoalDrawable`, `HearthLayout`.
- Bilah di bawah layar, sembunyi saat menggulir; geser alamat untuk pindah tab.
- Ikon: Lucide (ISC). Font: Gabarito (OFL).

## Struktur

```
core/src/lib.rs          bookmark, riwayat, unduhan, klasifikasi media, saran alamat, adblock + unit test
android/res/             warna, gaya, layout, ikon, string (Indonesia)
android/jniLibs/<abi>/   (opsional) taruh biner libaria2c.so untuk mesin aria2c lokal bawaan
android/java/.../
  MainActivity           bilah, tab, navigasi, lembar media & menu
  Pages                  WebView per tab + sniffer jaringan & observer DOM media
  Aria2Engine            daemon lokal libaria2c.so & klien JSON-RPC 2.0
  HlsDownloader          parser playlist .m3u8 (pilih kualitas) & pengunduh segmen paralel
  DashManifest           parser MPD DASH: SegmentTemplate, SegmentTimeline, SegmentList & BaseURL
  DashDownloader         pengunduh segmen DASH paralel & muxer video/audio ke MP4
  DownloadHub            koordinator aria2c / HLS / DASH / DownloadManager, notifikasi, wakelock
  DownloadFiles          ContentProvider lokal & ekspor otomatis ke Download/Ember (API 29+)
  DownloadsScreen        pengelola unduhan (Semua/Aktif/Selesai, progres, kecepatan, ETA)
  MediaItem, DownloadItem model media & catatan unduhan
  HomeView               beranda
  OmniScreen             kolom alamat dan saran
  TabsScreen             kartu tab
  LibraryScreen          bookmark dan riwayat
  SettingsScreen         pengaturan (termasuk Unduhan & aria2c) dan status
  Sheet, Snack, *Drawable, *Layout   komponen
```

## Mesin Unduhan aria2c & Deteksi Media

- **Deteksi media otomatis**: kombinasi sniffer jaringan (`shouldInterceptRequest` + klasifikasi Rust `Core.classifyMedia`) dan observer DOM ringan (`<video>`, `<audio>`, `<source>`). Bila media ditemukan, tombol unduh berwarna bara dengan lencana jumlah muncul di bilah alamat.
- **Stream HLS (`.m3u8`)**: membaca master playlist untuk memilih kualitas (resolusi/bitrate) lalu menggabungkan segmen menjadi berkas video `.ts`, dengan peringatan bila stream terenkripsi DRM/AES.
- **Stream DASH (`.mpd`)**: memilih kualitas video dan audio, mengunduh segmen secara paralel, lalu menggabungkan trek menjadi `.mp4` tanpa re-encoding melalui `MediaMuxer`. Mendukung `SegmentTemplate`, `SegmentTimeline`, `SegmentList`, byte-range, dan jeda/lanjut/batal.
- **Batasan DASH**: hanya VOD satu Period dengan trek MP4 non-DRM. DASH live, multi-Period, WebM, dan DRM ditolak dengan pesan yang jelas; manifest `.mpd` masih dapat diunduh mentah.
- **aria2c lokal (bundled)**: letakkan biner `aria2c` Android per ABI sebagai:
  - `android/jniLibs/arm64-v8a/libaria2c.so`
  - `android/jniLibs/armeabi-v7a/libaria2c.so`
  - `android/jniLibs/x86_64/libaria2c.so`
  `build.sh` otomatis membundelnya dan `AndroidManifest.xml` memakai `extractNativeLibs="true"` agar dapat dieksekusi di Android 10+.
- **aria2c RPC eksternal**: di *Pengaturan → Unduhan & aria2c*, isi alamat RPC (mis. dari Termux: `aria2c --enable-rpc --rpc-secret=...`) dan tekan **Tes koneksi RPC**.
- **Fallback otomatis**: bila `libaria2c.so` belum dibundel dan RPC eksternal belum aktif, unduhan tetap berjalan menggunakan `DownloadManager` sistem.
- **Magnet link**: tautan `magnet:` otomatis diarahkan ke `aria2c` (lokal atau RPC eksternal).

## Prasyarat

- Android SDK: `platforms;android-34`, `build-tools;35.0.0`, `ndk;27.0.12077973`
- Rust target: `rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android`
- JDK 17+ (dipakai JDK 21)
- `zip`, `unzip`

> Catatan: `d8` dari build-tools 34.0.0 (R8 8.2.2) crash dengan NPE untuk kelas `MainActivity`; pakai build-tools 35.0.0.

## Build

```bash
export ANDROID_HOME=$HOME/android-sdk
./build.sh
# hasil: ember-debug.apk (ditandatangani debug keystore)
```

## Install ke HP

```bash
adb install -r ember-debug.apk
```

atau salin APK ke HP dan aktifkan "Install unknown apps".

## Verifikasi

- `cargo test` (di `core/`) — unit test parsing url/aturan blokir/klasifikasi media/unduhan
- `apksigner verify --verbose ember-debug.apk`
- `unzip -l ember-debug.apk` — cek `classes.dex` + `lib/<abi>/libember_core.so` (+ `libaria2c.so` jika dibundel)

## Langkah berikutnya

- Build, lalu uji di perangkat
- Tab privat, Custom Tabs, daftar EasyList lengkap
- Dukungan dekripsi HLS AES-128 & remux fMP4/MP4
