## Catatan Rilis

### v1.3.6 (Build 134)
- **Perbaikan Audio `.m4a` (ALAC & AAC):** Menambahkan decoder audio perangkat lunak FFmpeg (`FfmpegAudioRenderer`) di atas decoder MediaCodec untuk memastikan audio `.m4a`, `.flac`, `.mp3`, `.opus`, dan `.vorbis` ter-decode bersih ke PCM 16-bit tanpa distorsi atau noise keras.
- **Kestabilan Pemutar & Video:** Pemutaran video tetap menggunakan decoder hardware (`MediaCodecVideoRenderer`), pemutar musik latar belakang dan kartu SD (MicroSD) tetap berjalan normal.

### v1.3.5 (Build 133)
- **Dukungan Kartu SD (MicroSD):** File lokal dari kartu SD yang berstatus Lokal + Cloud kini langsung diputar dari penyimpanan lokal tanpa mengunduh ulang.
- **Optimasi Performa Navigasi:** Perpindahan antar tab utama (`Beranda`, `Koleksi`, `Aktivitas`, `Pengaturan`) dibuat instan tanpa blocking di main thread.
- **Penyempurnaan UI Pemutar Musik:** Penyesuaian warna adaptif cover album di tema terang & gelap, tombol lirik yang lebih proporsional, serta label tombol unduh yang utuh.
