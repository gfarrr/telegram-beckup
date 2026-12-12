## Catatan Rilis

### v1.3.7 (Build 135)
- **Streaming Pratinjau Vidio Instan:** Mengambil chunk ujung berkas secara paralel agar atom `moov` MP4 terbaca lebih cepat sebelum unduhan penuh, mendukung prioritas seek byte-range, serta menampilkan progres buffering asli (`%` & MB) menggantikan angka detik simulasi.
- **Pembeda Buffering Awal vs Pemutaran Berjalan:** Kartu status buffering hanya tampil saat pemutaran belum dimulai; jika vidio macet di tengah akibat koneksi lambat, hanya tampil *spinner* polos.
- **Deteksi Cepat *Hanya Cloud* di Koleksi:** Memuat cache status lokal saat startup dan memverifikasi status file lokal secara massal tanpa tertahan pemindaian galeri, dengan warna badge biru-cyan agar kontras dari centang hijau.

### v1.3.6 (Build 134)
- **Perbaikan Audio `.m4a` (ALAC & AAC):** Menambahkan decoder audio perangkat lunak FFmpeg (`FfmpegAudioRenderer`) di atas decoder MediaCodec untuk memastikan audio `.m4a`, `.flac`, `.mp3`, `.opus`, dan `.vorbis` ter-decode bersih ke PCM 16-bit tanpa distorsi atau noise keras.
- **Kestabilan Pemutar & Video:** Pemutaran video tetap menggunakan decoder hardware (`MediaCodecVideoRenderer`), pemutar musik latar belakang dan kartu SD (MicroSD) tetap berjalan normal.

### v1.3.5 (Build 133)
- **Dukungan Kartu SD (MicroSD):** File lokal dari kartu SD yang berstatus Lokal + Cloud kini langsung diputar dari penyimpanan lokal tanpa mengunduh ulang.
- **Optimasi Performa Navigasi:** Perpindahan antar tab utama (`Beranda`, `Koleksi`, `Aktivitas`, `Pengaturan`) dibuat instan tanpa blocking di main thread.
- **Penyempurnaan UI Pemutar Musik:** Penyesuaian warna adaptif cover album di tema terang & gelap, tombol lirik yang lebih proporsional, serta label tombol unduh yang utuh.
