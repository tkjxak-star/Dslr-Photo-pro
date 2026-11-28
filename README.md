# Dslr photo

Aplikasi Android (Kotlin) untuk menyambung ke kamera DSLR/mirrorless lewat kabel USB (OTG, protokol PTP),
melihat foto di kartu memori, lalu mengunduh, menghapus, dan menjepret dari HP.

Ditulis dari nol; tidak memakai kode atau aset aplikasi lain.

## Fitur
- Koneksi USB-PTP (kelas Still Image), izin USB, auto-buka saat kamera dicolok.
- Galeri thumbnail (JPG dan RAW: NEF, CR2, CR3, ARW, RAF, DNG, ORF, RW2, dll).
- **Select All sekaligus**:
  - **Pilih semua**: JPG + RAW sekaligus (ketuk lagi untuk batal semua).
  - **Pilih semua JPG**: hanya JPG.
  - **Pilih semua RAW**: hanya RAW.
  - Penghitung "N dipilih" beserta rincian "x JPG · y RAW".
  - Tersedia di toolbar utama dan di mode seleksi (tekan lama foto).
- Unduh massal: JPG ke `Pictures/DslrPhoto`, RAW ke `Download/DslrPhoto`.
- Hapus massal dari kartu memori kamera (dengan konfirmasi).
- Jepret dari HP (PTP `InitiateCapture`).
- Pratinjau layar penuh untuk JPG.

## Cara membuat APK
1. Buka folder ini di Android Studio (Koala atau lebih baru) dan tunggu Gradle sync.
2. `Build > Build Bundle(s) / APK(s) > Build APK(s)`.
3. Jalankan unit test: `./gradlew test` (menguji logika Select All dan parser PTP).

## Catatan
- **Belum dikompilasi atau diuji di kamera sungguhan** (lingkungan pembuatan tidak punya Android SDK).
  Kemungkinan perlu perbaikan kecil saat build pertama.
- Kamera Canon EOS dan beberapa merek lain memakai perintah PTP khusus untuk jepret remote; `Jepret`
  bisa menampilkan "tidak mendukung". Daftar foto, unduh, dan hapus memakai PTP standar.
- Belum ada: live view, intervalometer, pengaturan ISO/aperture/shutter, Wi-Fi, bracketing.
- minSdk 29 (Android 10).
