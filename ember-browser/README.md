# Ember Browser (scaffold Android)

Prototipe browser ringan untuk Android: **core Rust (JNI) + layer Android WebView**. Terinspirasi dari Madify (browser Rust untuk Windows) — tapi bukan fork langsung, karena layer UI-nya ditulis ulang untuk Android.

## Status 0.3.0

UI ditulis ulang. Belum pernah di-build menjadi APK atau dijalankan di perangkat.

## Tampilan

- Abu dingin sebagai dasar, satu warna bara untuk hal yang sedang menyala. Terang, gelap, atau ikut sistem.
- Bara = tab: panas (aktif), hangat (terjaga di latar), dingin (tidur). Lihat `CoalDrawable`, `HearthLayout`.
- Bilah di bawah layar, sembunyi saat menggulir; geser alamat untuk pindah tab.
- Ikon: Lucide (ISC). Font: Gabarito (OFL).

## Struktur

```
core/src/lib.rs          bookmark, riwayat, saran alamat, adblock + unit test
android/res/             warna, gaya, layout, string (Indonesia)
android/java/.../
  MainActivity           bilah, tab, navigasi, lembar
  Pages                  WebView per tab
  HomeView               beranda
  OmniScreen             kolom alamat dan saran
  TabsScreen             kartu tab
  LibraryScreen          bookmark dan riwayat
  SettingsScreen         pengaturan dan status
  Sheet, Snack, *Drawable, *Layout   komponen
```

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

- `cargo test` (di `core/`) — unit test parsing url/aturan blokir
- `apksigner verify --verbose ember-debug.apk`
- `unzip -l ember-debug.apk` — cek `classes.dex` + `lib/<abi>/libember_core.so`

## Langkah berikutnya

- Build, lalu uji di perangkat
- Tab privat, Custom Tabs, daftar EasyList lengkap
