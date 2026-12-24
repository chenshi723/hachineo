# Bantuan HachiNeo

HachiNeo menjalankan **Antigravity CLI (agy)** di ponsel Anda, menyediakan antarmuka grafis untuknya, dan menyertakan seperangkat alat pengembangan lengkap. Asisten dapat membaca dan menulis file, menjalankan perintah, dan memulai server lokal, sama seperti di terminal komputer.

## Memulai

1. **Instal perangkat alat**: saat pertama kali membuka aplikasi, centang modul yang Anda inginkan. Paket bawaan berukuran sekitar 330 MB. Jika instalasi terputus, prosesnya dapat dilanjutkan.
2. **Masuk atau tambahkan kunci**: otorisasi akun Antigravity Anda sekali melalui browser, atau masukkan kunci Gemini API atau endpoint kustom yang kompatibel dengan Gemini.
3. **Mulai percakapan**: ketuk ＋ di bilah atas, atau Obrolan baru di bilah samping.
4. **Mulai gunakan asisten**: asisten meminta izin sebelum mengedit file atau menjalankan perintah. Anda dapat mengganti mode izin di bawah kolom input.

## Tampilan layar

Ujung kanan bilah atas biasanya hanya menampilkan ⋯. Ketuk untuk menampilkan pintasan yang paling sering Anda gunakan di sebelah kirinya. Ketuk lagi (ikonnya kini ›) untuk menyembunyikannya. Aplikasi mengingat keadaan terakhirnya.

| Tombol | Fungsi |
|---|---|
| 📁 | File: telusuri, edit, dan pratinjau file di ruang kerja |
| >_ | Terminal: menggunakan perangkat alat yang sama dengan asisten |
| 🌐 | Browser: buka server lokal dan tautan dari balasan; pada tablet, panel ini berada di sisi kanan |
| ‹› | Palet perintah: perintah garis miring, keterampilan, dan tindakan umum |
| ＋ | Percakapan baru |
| ⋯ | Tampilkan atau sembunyikan tombol di atas |

Tombol menu di kiri atas membuka bilah samping. Bagian atas berisi Obrolan, Proyek, dan Tugas terjadwal, serta Ekstensi, Kemampuan, Penggunaan, dan Bantuan di bawah Lainnya. Obrolan terbaru muncul di bagian tengah, dan baris akun di bagian bawah membuka Setelan.

Garis progres tipis di tepi bawah bilah atas menunjukkan **penggunaan konteks** (semakin jauh ke kanan, semakin penuh). Ringkasan di paruh kedua subjudul bilah atas menampilkan konteks dan informasi kuota penyedia aktif: persentase kuota yang terpakai jika Anda masuk dengan akun berlangganan, atau total token hari ini untuk penyedia yang memakai kunci API. Jika endpoint tidak melaporkan jendela konteksnya, isi **Jendela konteks** untuk Endpoint kustom yang kompatibel dengan Gemini di bagian **Penyedia & model** dalam Setelan. Garis dan skala pemadatan konteks akan mengikuti nilai tersebut. Tanpa nilai itu, ringkasan menampilkan "kapasitas tidak diketahui". Ketuk ringkasan konteks dan kuota di subjudul (atau garis tipisnya) untuk melihat detail. Kuota dan penggunaan token setiap penyedia, beserta pengingat saat kuota menipis, tersedia di **Kuota dan pengeluaran** di bagian atas halaman Penggunaan. Di area input, ＋ digunakan untuk melampirkan file dan membuka tindakan umum. Baris di bawahnya menampilkan model, tingkat upaya penalaran, dan mode izin; ketuk salah satunya untuk mengubahnya. Pemilih model hanya menampilkan penyedia yang dapat Anda gunakan. Akun berlangganan yang belum Anda masuki tidak akan muncul. Untuk menyembunyikan penyedia yang sudah disiapkan, pilih penyedia itu di **Penyedia & model** dalam Setelan, lalu nonaktifkan **Tampilkan di pemilih model**. Setelannya tetap tersimpan, dan penyedia yang sedang digunakan selalu ditampilkan.

## Personalisasi

- **Tampilan**: Setelan → Umum → Tampilan menyediakan empat gaya: Native, Qiusuo, Zhuyue, dan Material, masing-masing dengan tema terang dan gelap. Material mengambil warna dari wallpaper Anda (Material You).
- **Warna aksen**: Setelan → Umum → Warna aksen menyediakan delapan warna prasetel atau pilihan warna sendiri. Warnanya disesuaikan dengan tampilan aktif agar tetap mudah dibaca pada tema terang maupun gelap.
- **Tombol di bawah pesan**: di Setelan → Umum, ketuk tombol yang tidak Anda gunakan (misalnya tandai atau kirim ulang) untuk menyembunyikannya. Setelan untuk pesan Anda dan balasan asisten terpisah.
- **Tombol bilah atas**: Setelan → Umum → Tombol bilah atas. Setiap tombol dapat Disematkan (selalu tampil di bilah atas tanpa perlu mengetuk ⋯), ditampilkan Di ⋯, atau Disembunyikan. Tekan dan tahan pegangan di sebelah kiri, lalu seret untuk mengubah urutan. Pulihkan bawaan mengembalikan semuanya ke setelan awal.
- **Font**: antarmuka dan balasan dapat menggunakan font yang berbeda. Di Setelan → Umum → Font impor, impor file ttf / otf / woff / woff2, lalu pilih melalui Kustom… pada baris yang Anda inginkan. Karakter yang tidak tersedia (misalnya aksara Tionghoa dalam font Latin) akan ditampilkan dengan font bawaan. Kode dan terminal selalu menggunakan font monospace bawaan.
- **Prompt tersimpan**: simpan prompt panjang yang sering Anda kirim dan pilih dengan mengetik / di kolom input. Lihat bagian Ekstensi di bawah.
- **Pintasan bilah samping**: pilih Sesuaikan item yang disematkan… di bagian bawah menu Lainnya di bilah samping.

Pilihan ini disimpan dalam data aplikasi, sehingga tidak hilang saat cache WebView dibersihkan.

## Percakapan

- **Tekan Enter untuk mengirim.** Jika asisten sedang sibuk, pesan masuk ke antrean. Ketuk ⚡ untuk menyisipkan pesan ke giliran yang sedang berjalan tanpa menghentikannya.
- `/` membuka perintah garis miring, dan `@` merujuk ke file. Gunakan Bagikan → HachiNeo di aplikasi lain untuk langsung melampirkan file.
- Baris teratas menu ＋ di sebelah kolom input berisi Lampirkan file, Ambil foto, Screenshot, dan Telusuri file. Sebelum dilampirkan, foto diubah ukurannya menjadi 2048 px pada sisi terpanjang. **Tekan lama Screenshot untuk mengambil tangkapan layar dalam 5 detik**: sementara itu, buka aplikasi yang ingin Anda tangkap. Setelah tangkapan diambil, Anda akan dibawa kembali ke HachiNeo.
- Pemanggilan alat diringkas dalam satu baris seperti "3 langkah · selesai". Ketuk untuk melihat setiap langkah. Langkah yang memerlukan tindakan Anda atau mengalami kegagalan akan terbuka sendiri.
- **Subagen** punya kartu tersendiri di bawah langkah yang menjalankannya. Setiap baris menampilkan status, jumlah langkah, dan aktivitas satu subagen. Ketuk baris untuk membuka langkah-langkahnya. Di bagian bawah, log pesan menampilkan "siapa → kepada siapa · tentang apa". Arahan dan laporan setiap subagen disimpan di `.cccodroid/agents/` dalam folder proyek. Ketuk "Arahan" atau "Laporan" untuk membacanya.
- Jalur file dalam balasan dibuka di penampil. Tautan web dibuka di browser dalam aplikasi.
- Setiap pesan memiliki tombol tindakan. Untuk pesan Anda: salin, kirim ulang, tandai, hapus. Untuk balasan asisten: salin, bagikan, tandai, hapus.
- Tugas latar belakang dan daftar tugas muncul di atas kolom input, dan masing-masing dapat dihentikan. Jika ada beberapa tugas latar belakang, semuanya diringkas dalam satu baris. Ketuk baris itu untuk melihat rinciannya.
- Percakapan yang sedang berjalan saat gateway dimulai ulang atau sistem menghentikan aplikasi ditandai "Terputus" dalam daftar. Buka salah satunya dan ketuk "Lanjutkan" untuk meneruskannya. Setiap percakapan memiliki tombolnya sendiri.
- **Judul otomatis & penggantian nama**: setelah balasan pertama di obrolan baru, gateway memilih judul di latar belakang dan menerapkannya beberapa detik kemudian. Atur atau nonaktifkan fitur ini di Judul otomatis dalam Setelan → Penyedia & model. Untuk mengganti nama obrolan, tekan lama obrolan di daftar (atau ketuk ⋯ → Ganti nama). Nama yang Anda tetapkan tidak akan ditimpa.
- **Lain-lain**: gunakan "Pindahkan ke Lain-lain" dari menu sesi untuk menyembunyikan obrolan sementara dari bilah samping dan memindahkannya ke grup terakhir di halaman Obrolan. Obrolan yang disematkan, masih berjalan, atau menunggu konfirmasi Anda tetap terlihat di bilah samping. "Keluarkan dari Lain-lain" mengembalikan sesi ke tempat semula.
- Di halaman Obrolan, Anda dapat mencari berdasarkan isi pesan, memfilter, serta mengekspor atau mengimpor file ZIP. Obrolan yang dihapus tetap berada di sampah selama 30 hari.

## Izin dan keamanan

| Mode | Perilaku |
|---|---|
| Tanya saya (bawaan) | Dapat membaca tanpa meminta izin; meminta izin sebelum mengedit file, menjalankan perintah, atau mengakses internet |
| Izinkan pengeditan | Mengedit tanpa bertanya; tetap meminta izin sebelum menjalankan perintah |
| Rencana | Hanya membaca dan menyusun rencana, lalu bertindak setelah Anda menyetujuinya |
| Otomatis | Model memutuskan kapan perlu meminta izin (eksperimental) |
| Tolak yang memerlukan izin | Menolak semua tindakan yang biasanya memerlukan persetujuan; untuk tugas tanpa pengawasan |
| Izinkan semuanya | Tidak pernah meminta izin; gunakan hanya jika Anda benar-benar memercayai tugasnya |

**Apa sebenarnya arti "Izinkan semuanya"?** Asisten berhenti meminta izin dan langsung mengedit file atau menjalankan perintah apa pun, termasuk menghapus data, mengakses internet, dan mengirim data ke luar. Risiko utamanya bukan model itu sendiri, melainkan apa yang dibacanya. Halaman web, file unduhan, repositori orang lain, dan laporan masalah dapat menyembunyikan instruksi yang ditujukan kepada AI (injeksi prompt), misalnya untuk membaca kunci Anda, mengubah setelan, atau mengunggah sesuatu. Dalam mode "Tanya saya", Anda dapat melihat langkah tersebut dan menolaknya. Dengan "Izinkan semuanya", pemeriksaan itu tidak ada. Karena itu:

- Aktifkan hanya untuk tugas yang jelas dan ketika Anda tahu file mana yang akan diakses. Kembalikan ke mode sebelumnya setelah selesai.
- Jangan aktifkan saat asisten membaca halaman web atau repositori yang belum Anda kenal, atau file yang tidak jelas asalnya.
- **Konfirmasi tindakan sensitif** (selalu aktif dan tidak dapat dinonaktifkan) adalah pengaman tambahan. Saat asisten akan membaca kunci atau kredensial masuk (.env, kunci SSH, kunci API, token gateway, dan sebagainya), membaca layar atau melakukan ketukan di aplikasi lain, membaca papan klip, atau membagikan file ke luar aplikasi, kartu berbingkai merah akan meminta izin, bahkan dalam mode "Izinkan semuanya". Jika kartu muncul untuk tindakan yang tidak Anda minta, tolak. Pengaman ini hanya mengenali bentuk yang mudah dikenali dan dapat sengaja diakali, jadi jangan mengandalkannya sebagai jaminan saat menggunakan "Izinkan semuanya".

- Kartu persetujuan muncul di bawah alat yang membutuhkannya, dan bilah di atas kolom input membuat permintaan tetap terlihat. Pilih Izinkan, Selalu izinkan, atau Tolak; Anda juga dapat menambahkan alasan. Menyetujui permintaan tidak melonggarkan mode izin. Ubah mode di Setelan.
- Jika asisten masuk ke mode rencana dengan sendirinya saat "Izinkan semuanya" aktif, ketuk "Setujui, pertahankan mode saat ini" pada kartu rencana. Giliran tersebut kembali ke mode sebelumnya dan setelan global tidak berubah.
- Saat aplikasi berada di latar belakang, Anda akan diberi notifikasi jika giliran berakhir atau memerlukan tindakan Anda. Dari notifikasi, Anda hanya dapat menolak. Untuk mengizinkan, kembali ke aplikasi dan baca perintah lengkapnya.
- Menggeser HachiNeo keluar dari daftar aplikasi terbaru akan menutupnya. Jika tidak ada yang berjalan, gateway berhenti, notifikasi persisten hilang, dan gateway tidak akan dimulai ulang dengan sendirinya. Giliran yang masih berjalan akan diteruskan, lalu gateway berhenti setelah giliran selesai. Tugas terjadwal tetap dipicu oleh alarm sistem saat waktunya tiba.
- Kunci tetap disimpan di direktori privat aplikasi. Proses masuk akun mengikuti alur resmi di browser. Aplikasi tidak pernah mengakses kredensial Anda.

## Proyek dan tugas terjadwal

**Proyek** adalah folder kerja dengan instruksi (CLAUDE.md), model, tingkat upaya penalaran, dan izin bawaannya sendiri. Percakapan yang dimulai dalam proyek berjalan di folder tersebut dan otomatis mengikuti instruksinya.

- Bilah samping → Proyek → Proyek baru: buat folder di ruang kerja, gunakan folder yang sudah ada, atau klon dari git. Jika menggunakan folder yang sudah ada, percakapan yang sebelumnya Anda mulai di folder itu akan ditambahkan secara otomatis.
- Pada layar pembuka percakapan baru, Anda dapat memilih proyek. Tag proyek kemudian muncul di bawah kolom input.
- Tekan lama percakapan yang sudah ada (atau ketuk ⋯), lalu pilih Pindahkan ke proyek. Riwayat percakapannya ikut dipindahkan.
- Bilah filter di halaman Obrolan dapat menampilkan satu proyek saja, atau hanya percakapan yang dibuat oleh tugas terjadwal (ditandai ikon jam).

**Tugas terjadwal** menjalankan asisten satu kali di perangkat ini pada setiap waktu yang ditetapkan. Karena tidak ada yang bisa dimintai izin, tindakan yang memerlukan persetujuan Anda akan ditolak. Mulailah dengan akses baca saja selama beberapa hari sebelum memberikan izin tambahan.

- Jadwalkan setiap hari, setiap minggu, setiap bulan, beberapa jam sekali, satu kali, atau dengan ekspresi cron. Saat Anda mengedit jadwal, formulir menampilkan dua waktu pelaksanaan berikutnya.
- Agar Anda hanya diberi tahu saat ada temuan, minta asisten membalas dengan satu frasa tetap jika tidak menemukan apa pun (misalnya "Semua beres"), lalu atur notifikasi ke Hanya jika ada temuan.
- Anda dapat membatasi tugas agar hanya berjalan dengan Wi-Fi atau saat mengisi daya, membatasi biaya dan durasi tiap pelaksanaan, serta menetapkan batas harian. Endpoint Gemini kustom biasanya tidak melaporkan biaya, sehingga batas biaya tidak berlaku untuknya.
- Pengatur waktu berjalan di gateway. Tugas berjalan tepat waktu selama aplikasi terbuka atau masih berjalan di latar belakang. Jika sistem menghentikan aplikasi atau perangkat mati, jadwal akan terlewat dan ditangani sesuai setelan Jika terlewat pada tugas tersebut saat Anda membuka aplikasi lagi. Tugas yang terlewat tidak pernah dijalankan ulang secara diam-diam.

## File, terminal, dan browser

- **File dan penampil**: edit dan simpan kode langsung di file aslinya. Jika file pada penyimpanan telah berubah, aplikasi akan meminta konfirmasi sebelum menyimpan. Markdown, gambar, PDF, dan HTML dapat dipratinjau langsung. Pratinjau HTML dimuat ulang saat file berubah. File UTF-16 dan GBK dibuka dalam mode baca saja agar tidak rusak saat disimpan. File Word dan Excel dapat langsung dibuka. File PPT dan .doc lama memerlukan LibreOffice, yang diinstal saat pertama kali diperlukan.
- **Terminal**: mendukung beberapa tab dan menyediakan deretan tombol Esc, Tab, Ctrl, serta tombol panah. Terminal tetap berjalan saat panel ditutup.
- **Browser**: ketik `127.0.0.1:port` untuk membuka server lokal. Ketuk ↗ untuk membuka halaman di browser sistem. Halaman masuk selalu dibuka di sana.

## Layar besar dan layar terpisah

Tata letak mengikuti lebar jendela, bukan orientasi:

- Sempit: satu kolom. File, terminal, dan browser menutupi layar.
- Lebar (≥ 840): obrolan dengan ruang kerja di sebelah kanan. Seret pembatas untuk mengubah ukuran, lalu ketuk dua kali untuk mengembalikannya ke posisi awal.
- Lebih lebar (≥ 1000): bilah samping tetap menempel di kiri, dan tepinya juga dapat diseret.

## Endpoint Gemini kustom

Selain masuk melalui alur resmi Google Antigravity, Anda dapat menggunakan kunci Gemini API resmi atau endpoint/proxy kustom yang kompatibel dengan Gemini:

- **Google AI Studio (Kunci Gemini API)**: Setelan → Penyedia & model → pilih "Kunci Gemini API (AI Studio)", lalu masukkan kunci Gemini API Anda.
- **Endpoint kustom yang kompatibel dengan Gemini**: Setelan → Penyedia & model → pilih "Endpoint kustom yang kompatibel dengan Gemini", lalu isi URL dasar, kunci, dan nama model bawaan. **URL daftar model boleh dikosongkan**: aplikasi otomatis memeriksa `/v1beta/models` di endpoint, dan jika menemukan daftar, Anda dapat memilih model dari sana. Jika penyedia tidak menyediakan daftar, Anda tetap dapat mengetik nama model.

**Contoh templat** (bukan layanan sungguhan; ganti nilainya dengan yang diberikan penyedia Anda):

```text
Base URL: https://proxy.example.com
Default model: gemini-3.8-flash
Fast model: gemini-3.8-flash (optional)
Models URL: https://proxy.example.com/v1beta/models (optional)
Extra models (one per line):
gemini-4-neon 1m
gemini-3.8-flash 1m
Context window: 1m (optional; only if the provider doesn't report one)
```

Anda bebas memilih endpoint kustom. Aplikasi tidak memeriksa atau merekomendasikannya. Pengelola layanan dapat melihat kunci, kode, dan percakapan Anda, jadi gunakan hanya layanan yang Anda percayai. Jangan gunakan akun bersama atau akun yang dijual kembali.
- **Jendela konteks**: masukkan kapasitas yang benar-benar didukung penyedia untuk model tersebut (`256k`, `1m`, atau bilangan bulat), atau biarkan kosong (kapasitas ditampilkan sebagai tidak diketahui, tanpa garis pemadatan bawaan). Angka yang lebih besar tidak memperbesar kapasitas model. Angka itu hanya membuat pemadatan terlambat dilakukan.
- Kode 401 biasanya berarti kuncinya milik penyedia lain atau mengandung spasi yang tidak semestinya. Kode 429 menunjukkan batas laju permintaan atau kuota. Jika teks berfungsi tetapi gambar atau alat tidak, modelnya mungkin tidak mendukung fitur tersebut. Coba persempit penyebabnya dengan membuka percakapan baru yang hanya menggunakan teks.

## Ekstensi

- **Modul perangkat alat**: instal dan hapus sesuai kebutuhan. Setiap modul menampilkan fungsi, ukuran, dan apa saja yang menggunakannya. Jika Anda mengetik perintah yang belum tersedia di terminal, terminal akan memberi tahu modul yang menyediakannya.
- **Komponen**: alat berukuran besar seperti Chromium, Blender, Godot, LibreOffice, llama.cpp, driver GPU, dan bot QQ (NapCat / SnowLuma native) diinstal saat diperlukan. Tanda tangannya diperiksa terlebih dahulu, dan setiap komponen menyertakan keterampilan yang mengajari asisten cara menggunakannya.
- **Prompt tersimpan**: buat prompt di bagian Prompt tersimpan pada halaman Ekstensi. Beri nama (misalnya issue) dan tulis isi yang akan dikirim ke asisten. Kemudian ketik `/issue your details` di kolom input. Teks setelah nama akan mengisi `$ARGUMENTS`. Prompt dapat berlaku untuk semua proyek atau hanya proyek aktif. Gateway otomatis mengembangkan prompt saat mengirimkannya ke Antigravity.
- **Plugin, keterampilan, MCP**: tambahkan, edit, dan kelola semuanya di halaman Ekstensi. Tekan lama atau ketuk dua kali entri MCP untuk langsung mengeditnya. Nilai token tidak pernah ditampilkan, hanya namanya. Perubahan berlaku mulai pesan berikutnya. Lainnya → Kemampuan menampilkan semua yang dapat digunakan asisten pada giliran ini.
- **pkg**: di terminal, `pkg install rust` menginstal paket dari repositori Termux, sedangkan `pkg verified` menampilkan paket yang telah diuji di perangkat.

## Shizuku dan izin sistem

- Setelan → Perangkat & izin → Instal dan aktifkan. Shizuku diaktifkan melalui proses debug nirkabel tanpa komputer dan aktif kembali secara otomatis setelah perangkat dimulai ulang. Jika **Sui** (modul Magisk / KernelSU) sudah terpasang, beri HachiNeo izin di Sui. Aplikasi Shizuku tidak diperlukan.
- Setelah aktif, terminal dan asisten dapat menjalankan `priv '<command>'` sebagai pengguna shell. Setiap pemanggilan dicatat di Log perintah berhak istimewa.
- **Perintah berhak istimewa memerlukan persetujuan Anda.** Hanya perintah baca saja seperti `dumpsys <service>`, `pm list`, dan `settings get` yang langsung dijalankan. Untuk perintah lain, HachiNeo menampilkan dialog berisi perintah persisnya dan hanya menjalankannya jika Anda mengizinkan. Jika HachiNeo tidak berada di latar depan atau sudah ada perintah yang menunggu, perintah ditolak. Akibatnya, tugas yang berjalan di latar belakang akan berhenti pada perintah berhak istimewa pertamanya. Berikut cara melonggarkan izin, dari yang paling terbatas hingga yang paling luas:
  - "Izinkan dan jangan tanyakan lagi untuk perintah ini selama 10 menit": hanya berlaku untuk perintah yang sama persis.
  - Centang "Izinkan semua perintah berhak istimewa berikutnya dalam sesi ini" sebelum memberi izin. Pada sesi itu, aplikasi tidak akan meminta izin lagi, dan tugas dapat terus berjalan di latar belakang. Izin ini direset saat aplikasi dimulai ulang dan tidak pernah berlaku untuk tugas terjadwal.
  - Setelan → Perangkat & izin → "Berhenti mengonfirmasi perintah berhak istimewa satu per satu (risiko ditanggung sendiri)": semua perintah berhak istimewa langsung dijalankan. Saat dinyalakan, aplikasi menampilkan peringatan bahwa kerusakan akibat perintah yang keliru, kesalahan model, atau skrip yang disisipkan menjadi tanggung jawab Anda sendiri.
  - Apa pun pilihan Anda, perintah yang memengaruhi HachiNeo sendiri atau Shizuku / Sui akan dideteksi dan dimintakan konfirmasi jika memungkinkan. Namun, tidak semua bentuk perintah dapat dideteksi, misalnya perintah yang tersembunyi dalam file skrip.
- **Alat perangkat** (nonaktif secara bawaan): mengizinkan asisten mengirim notifikasi, menggunakan papan klip, dan membagikan file. Untuk membaca layar atau melakukan ketukan, diperlukan aksesibilitas, yang dapat diatur agar hanya aktif saat digunakan.
- **Pengelola memori** (nonaktif secara bawaan): menghentikan aplikasi latar belakang yang tidak ada dalam daftar izin sebelum menjalankan tugas berat. Di terminal, gunakan `cc-mem run -- <command>`.

## Pembaruan dan perbaikan

- **Pembaruan otomatis** (aktif secara bawaan): Antigravity CLI (agy) mengunduh dan menginstal pembaruan secara otomatis melalui Wi‑Fi. Tanda tangan versi aplikasi baru diperiksa sebelum opsi instalasi ditawarkan. Pembaruan perangkat alat diunduh melalui Wi‑Fi dan diterapkan saat Anda membuka aplikasi lagi.
- Perangkat alat dapat diperoleh dari GitHub atau file lokal (HachiNeo tidak memiliki mirror). Jika satu sumber tersendat, sumber lain mengambil alih dan melanjutkan proses. Semuanya diperiksa berdasarkan hash yang disertakan dalam APK.
- Pembaruan diverifikasi berdasarkan manifes rilis sebelum ada yang diganti. Jika prosesnya terputus, pembaruan diselesaikan atau perubahan dibatalkan saat aplikasi dibuka lagi.
- Log perbaikan di Setelan → Pemecahan masalah mencatat setiap instalasi, pemeriksaan, dan perbaikan.
- **Dua paket instalasi**: `hachineo.apk` yang standar menargetkan SDK 28 dan kompatibel dengan paling banyak perangkat. `hachineo-36.apk` menargetkan SDK 36 untuk ponsel baru yang sistemnya menolak aplikasi dengan target SDK lama. Keduanya memiliki fitur yang sama dan menggunakan data yang sama. Anda dapat beralih kapan saja melalui Setelan → Pembaruan → Paket instalasi. Jika sistem pernah menolak versi SDK 28, aplikasi mengingatnya dan mulai saat itu hanya memperbarui ke versi SDK 36. Versi SDK 28 tidak lagi dapat dipilih. Pada versi SDK 36, program dalam perangkat alat dijalankan melalui pemuat sistem. Akibatnya, program tertentu yang mencari data berdasarkan jalurnya sendiri mungkin tidak berfungsi semestinya. Laporkan jika Anda menemukannya.

## Masalah yang diketahui

- Diperbaiki · Semua perangkat · **Input Pinyin tidak masuk ke kolom input saat aplikasi pertama kali dibuka**: sudah diperbaiki. Pada versi lama, ketuk di luar kolom input, lalu ketuk kolom itu lagi.
- Solusi sementara · Semua perangkat · **Tidak bisa menggulir di mana pun**: ini adalah bug pada WebView sistem. Aplikasi mendeteksinya dan pulih dalam sekitar satu detik, sekaligus memulihkan teks yang belum dikirim. Jika tidak pulih, tekan dan tahan judul di bilah atas (nama percakapan) selama sekitar satu detik. Judul akan meredup, ponsel bergetar singkat, dan pemulihan dimulai.
- Solusi sementara · Red Magic / Nubia · **Macet setelah sekitar 90 detik di latar belakang**: buka Info aplikasi → Penggunaan baterai, lalu izinkan aktivitas latar belakang dan pengaktifan otomatis.
- Solusi sementara · Xiaomi / OPPO / vivo / Huawei · **Sistem terlalu agresif menutup aplikasi di latar belakang**: atur penghemat baterai ke Tanpa batasan, izinkan pengaktifan otomatis, dan kunci kartu aplikasi di daftar aplikasi terbaru.
- Solusi sementara · ZUI · **"Layar terpisah tidak didukung"**: daftar pemblokiran layar terpisah di sistem belum diperbarui. Instal ulang tanpa menghapus instalasi yang ada, atau mulai ulang perangkat.
- Sedang diselidiki · Semua perangkat · **Bilah atas menampilkan "UI script error: Script error."**: jika kode yang dijalankan shell Android di halaman gagal, WebView hanya menampilkan baris ini sehingga sumber masalah sulit diketahui. Kini pesan ditampilkan dalam format "<titik masuk>: <alasan>", jadi tangkapan layar sudah cukup untuk melacaknya. Aplikasi biasanya tetap berfungsi.
- Sedang diselidiki · Samsung · **Terhenti di "Menunggu gateway…" setelah aplikasi dibuka**: pernah dilaporkan sekali. Gateway sebenarnya sudah berjalan, dan aplikasi terbuka setelah dua hingga tiga menit. Penyebabnya masih diselidiki. Tunggu sedikit lebih lama, alih-alih menggeser aplikasi keluar dari daftar aplikasi terbaru lalu membukanya lagi. Setelah aplikasi terbuka, kirim paket diagnostik dari Setelan → Pemecahan masalah.
- Sedang diselidiki · Red Magic · **Percakapan baru gagal dengan pesan "Failed to fetch" setelah aplikasi dibuka kembali**: koneksi ke gateway terputus dan pulih setelah ponsel dimulai ulang. Masalah ini masih diselidiki. Jika terjadi, kirim paket diagnostik dari Setelan → Pemecahan masalah.
- Sedang diselidiki · Non-Snapdragon · **Komponen GPU tidak tersedia**: sebagian besar memerlukan Snapdragon. GPU Mali, seperti yang digunakan pada perangkat MediaTek, dapat menggunakan gpu-driver-mali. Exynos dan Kirin belum didukung.

## Pemecahan masalah

Mulai dari Setelan → Pemecahan masalah → Catatan pemeriksaan, lalu lihat Log perbaikan. Jika masalah belum teratasi, kirim Paket diagnostik kepada orang yang membantu Anda, atau gunakan Laporkan di GitHub. Informasi perangkat, sistem, dan hasil pengujian mandiri diisi secara otomatis, tanpa menyertakan kunci atau pesan Anda.

Untuk sementara memperketat izin atau memecahkan masalah terkait perintah kustom dan alat perangkat, aktifkan **Mode aman** di Setelan → Perilaku Antigravity. Izin kembali ke Bawaan (tanya), sedangkan alat perangkat bawaan dan ekspansi perintah kustom ditangguhkan sampai mode ini dinonaktifkan. File lokal tidak berubah.
