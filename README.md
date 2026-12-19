# ChessVision Overlay (Chess.com Real-Time Analyzer)

Aplikasi Android native (**Kotlin + Jetpack Compose**) untuk analisis papan catur **Chess.com** secara real-time menggunakan **MediaProjection**, deteksi papan & bidak **pure Kotlin (`IntArray`)**, dan engine **Stockfish UCI (`arm64-v8a`)**.

## Fitur Utama
- **Auto-Detect Papan Bebas Tema:** deteksi otomatis kisi 8×8 rasio 1:1 dan inferensi 2 warna dominan berselang-seling (`Otomatis`), lengkap dengan preset cepat (`Green`, `Brown`, `Blue`, `Purple`, `Gray`, `Kustom`), live swatch warna papan, *per-square background removal*, serta opsi `Kalibrasi Manual` & `Pakai Auto`.
- **UI Material You Google Pixel:** 3 tab ringkas (**Mesin & Gaya** | **Papan & Visual** | **Lisensi**) mendukung `dynamicDarkColorScheme`/`dynamicLightColorScheme` (Android 12+ / API 31+) dengan fallback tonal Pixel Blue, mode Ikuti Sistem/Gelap/Terang, dan floating pill + panel diagnostik.
- **Anti-Self-Capture & Deteksi Giliran Akurat:** menyembunyikan seluruh elemen overlay papan dengan jeda adaptif refresh rate (`55–95 ms`), verifikasi timestamp & residu warna panah (maks. 3× retry), *per-square masked frame diff*, *diff-based turn inference*, serta *strict arrow ownership guard*.
- **Integrasi Stockfish 19 UCI:** `MultiPV` 1–5, preset kecepatan (`Ultra Cepat 80 ms` s/d `Depth Manual`), batas `UCI_Elo`/`Skill Level` dinamis, 4 gaya main, opening book lokal (offline), *Opponent Threat Detector*, dan Hash/Transposition Table tetap hangat di antara langkah normal.
- **Klasifikasi Bidak `wp` vs `wr` (Template Schema v2):** fitur bentuk ternormalisasi (`NormalizedShapeFeatures`) dengan health check template otomatis.
- **Pengujian:** **24 unit test lulus** (`./gradlew testDebugUnitTest`).

## Catatan Repository
Binary **`libstockfish.so`** (~96 MiB) dan file build **APK/AAB** **tidak di-commit ke Git** (dikecualikan melalui `.gitignore`).

## 1. Menempatkan Binary Stockfish (`arm64-v8a`)
1. Unduh atau kompilasi binary Stockfish resmi untuk Android `arm64-v8a` (build Bionic/Android dengan NNUE tertanam, **bukan** binary Linux desktop glibc).
2. Rename binary executable menjadi **`libstockfish.so`** dan letakkan di:
   ```
   app/src/main/jniLibs/arm64-v8a/libstockfish.so
   ```
3. `AndroidManifest.xml` sudah mengaktifkan `android:extractNativeLibs="true"` dan `app/build.gradle.kts` mengaktifkan `packaging.jniLibs.useLegacyPackaging = true`, sehingga Android mengekstrak binary ke `applicationInfo.nativeLibraryDir + "/libstockfish.so"` untuk dijalankan via `ProcessBuilder`.

## 2. Menyiapkan 12 Template Bidak `Neo`
- **Opsi 1 (Direkomendasikan — Ekstraksi 1-Klik di Aplikasi):**
  1. Ambil 1 screenshot papan Chess.com **posisi awal** yang bersih.
  2. Buka tab **Papan & Visual** → kartu **Tema Papan & Template Neo** → tekan **Ekstrak 12 Template Neo (Posisi Awal)**.
  3. Template v2 disimpan di penyimpanan internal aplikasi (`files/templates/neo/`).
- **Opsi 2 (Bundle di APK):**
  Salin 12 file PNG transparan (`wk.png`, `wq.png`, `wr.png`, `wb.png`, `wn.png`, `wp.png`, `bk.png`, `bq.png`, `br.png`, `bb.png`, `bn.png`, `bp.png`) ke:
  ```
  app/src/main/assets/templates/neo/
  ```

## 3. Build & Unit Test
```bash
./gradlew testDebugUnitTest assembleDebug --no-daemon
```
Output APK debug: `app/build/outputs/apk/debug/app-debug.apk`.

## Lisensi & Atribusi
Aplikasi ini menjalankan engine catur open-source **Stockfish** melalui protokol UCI.
Stockfish dilisensikan di bawah **GNU General Public License v3.0 (GPLv3)** — sumber resmi: https://github.com/official-stockfish/Stockfish
