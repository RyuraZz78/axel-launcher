# Axel Launcher — Minecraft Java Edition di Android

Launcher ringan Kotlin + Jetpack Compose. Dokumen ini titik masuknya:
arsitektur, struktur, cara menjalankan kode inti, dan batasan teknis jujur.

---

## 1. Ringkasan Arsitektur & Alur Anti-Memory-Leak

### Layer (monorepo modul tunggal `app` dulu, split saat modul tumbuh)

```
UI (Compose, lifecycle-aware)
  └─ ViewModel (StateFlow<T> immutable) — tidak pernah simpan Context
       └─ Repository / UseCase (coroutine, Dispatchers.IO/Default)
            ├─ InstanceStore   (file JSON per instance di filesDir/instances/<id>/)
            ├─ ModrinthClient  (OkHttp streaming, pagination)
            ├─ DownloadQueue   (1 worker, progress per item, bisa cancel)
            ├─ RuntimeManager  (shared Java runtime di-cache, symlink/ref-count)
            └─ MusicController (Media3, MediaSession dilepas via DisposableEffect)
Native (opsional, fase lanjut)
  └─ JNI bridge: hashing SHA-1 & ekstraksi ZIP besar (streaming, buffer 8–64KB)
```

### Aturan anti-leak yang ditegakkan di kode (bukan sekadar niat)

| Risiko | Pencegahan di Axel |
|---|---|
| `Context`/`Activity` di singleton/ViewModel | ViewModel & repository hanya terima `applicationContext` sekali, atau lebih baik path `File` hasil resolve di `Application`. Callback UI selalu lewat `StateFlow`. |
| Listener / player bocor | `DisposableEffect` di Compose: `onDispose { player.release(); exoPlayer.stop() }`. Service musik `onDestroy` wajib `release()`. |
| Coroutine liar | Semua kerja di `viewModelScope` / scope milik Queue yang di-`cancel()` saat manager destroy. `ON_STOP` lifecycle → pause video & throttle animasi. |
| Heap meledak saat unduh | OkHttp `ResponseBody.byteStream()` + `BufferedInputStream`, tulis per-chunk 8KB ke file, update progress per-chunk (throttle 100ms). Tidak pernah `readBytes()` untuk file besar. |
| Bitmap raksasa | Coil `size(screenPx)`, `memoryCachePolicy` dibatasi di Potato Mode. Palette diekstrak dari bitmap yang sudah di-downscale (max 112px sisi terpanjang). |
| Daftar panjang | `LazyColumn`/`LazyGrid` + pagination Modrinth (`offset`/`limit`), bukan load semua. |
| LMK (Low Memory Killer) | Alokasi RAM JVM per instance divalidasi terhadap `ActivityManager.memoryClass` / total RAM device (lihat `MemoryGuard`). Potato Mode menolak alokasi > 40% RAM fisik. |

### Alur data tipikal
`MainActivity` → `AxelAppNav` (Compose Navigation) → Screen (collect `StateFlow`
via `collectAsStateWithLifecycle`) → ViewModel → Repository → DISK/JARINGAN.
Tidak ada global `var` yang menahan referensi layar.

---

## 2. Struktur Folder Proyek

```
AxelLauncher/
├─ settings.gradle.kts / build.gradle.kts          # root build, plugin versions
├─ gradle/libs.versions.toml                       # katalog versi (satu sumber)
├─ gradle/wrapper/
├─ app/
│  ├─ build.gradle.kts                             # Compose, Media3, Coil, OkHttp
│  ├─ src/main/
│  │  ├─ AndroidManifest.xml
│  │  ├─ java/com/axel/launcher/
│  │  │  ├─ MainActivity.kt                        # entry, tidak simpan Context global
│  │  │  ├─ AxelApplication.kt                     # inisialisasi store (applicationContext saja)
│  │  │  ├─ core/
│  │  │  │  ├─ theme/DynamicColorExtractor.kt     # Palette ringan → aksen UI
│  │  │  │  ├─ theme/AxelTheme.kt                 # Material You + fallback dinamis
│  │  │  │  ├─ memory/MemoryGuard.kt              # deteksi RAM, validasi alokasi JVM
│  │  │  │  └─ perf/PotatoMode.kt                 # profil Ultra Low-End (cache, blur, animasi)
│  │  │  ├─ feature/instance/
│  │  │  │  ├─ InstanceModels.kt                  # Instance, LoaderType, status
│  │  │  │  ├─ InstanceRepository.kt              # CRUD + duplikasi + playtime
│  │  │  │  └─ InstanceViewModel.kt
│  │  │  ├─ feature/modrinth/
│  │  │  │  ├─ ModrinthClient.kt                  # API v2: search, versions (streaming)
│  │  │  │  └─ ModManagerViewModel.kt
│  │  │  ├─ feature/background/
│  │  │  │  └─ DynamicBackground.kt               # gambar/video, pause ON_STOP, throttled
│  │  │  ├─ feature/music/
│  │  │  │  ├─ YtMusicRepository.kt               # NewPipeExtractor: cari + resolve stream YT Music
│  │  │  │  └─ MusicPlayerController.kt           # Media3 ExoPlayer, playlist YT Music tersimpan
│  │  │  ├─ feature/touchcontrol/
│  │  │  │  ├─ OverlayConfig.kt                   # tema Nebula/Kosmik/Minimal + layout
│  │  │  │  └─ TouchOverlay.kt                    # D-pad, tombol, hotbar (Compose)
│  │  │  └─ feature/launch/
│  │  │     └─ LaunchProfile.kt                   # argumen JVM, validasi LMK sebelum play
│  │  └─ res/ (mipmap, values, xml/file_paths.xml)
│  └─ cpp/ (fase 2, opsional) CMakeLists.txt + hashing JNI streaming
└─ docs/ARCHITECTURE.md                            # versi panjang dokumen ini
```

> Modul Gradle terpisah (`:core`, `:feature-*`) sengaja **belum** dibuat:
> satu modul `app` lebih cepat dirawat untuk proyek solo, dan paket-paket di
> atas sudah memetakan batas modul agar split nanti tinggal pindah folder.

---

## 3. Kode Inti (di dalam `app/src/main/java/com/axel/launcher/`)

- **`core/theme/DynamicColorExtractor.kt`** — ekstrak warna dominan dari
  gambar/frame video di background thread, bitmap di-downscale dulu, hasil
  jadi `ColorScheme` aksen. Tidak menahan `Context` (bitmap diteruskan).
- **`core/theme/AxelTheme.kt`** — tema minimalis Material You; memakai hasil
  ekstraksi bila tersedia, fallback ke skema statis.
- **`feature/instance/*`** — model instance (versi MC, loader
  Fabric/Forge/NeoForge/Quilt, RAM khusus, folder terisolasi), CRUD,
  duplikasi, playtime, jumlah mod.
- **`feature/modrinth/ModrinthClient.kt`** — Modrinth API v2: pencarian
  terpaginasi, daftar versi yang cocok (game version + loader), unduhan
  streaming dengan progress + cancel.
- **`feature/background/DynamicBackground.kt`** — gambar (Coil, ukuran
  layar) atau video pendek looped+mute (Media3 `ExoPlayer`), auto-pause
  saat `ON_STOP` / saat game berjalan.
- **`feature/music/*`** — pemutar dengan sumber **wajib YouTube Music**:
  `YtMusicRepository` memakai NewPipeExtractor v0.27.1 (lewat JitPack) untuk
  mencari lagu di music.youtube.com (filter `MUSIC_SONGS`) lalu mengambil
  URL stream audio (`StreamInfo.getInfo`, utamakan M4A progressive, fallback
  WebM/Opus). `MusicPlayerController` memutar stream itu dengan Media3
  ExoPlayer (header Origin/Referer YouTube Music), menyimpan playlist
  berbasis `videoId` + volume di prefs `axel_music`, dan resolve di
  `Dispatchers.IO`. Kontrol: cari, putar, tambah/hapus playlist, play/pause,
  next/prev, seek, volume, ducking opsional. Integrasi **tidak resmi** (bukan
  API resmi YouTube/YouTube Music) — lihat catatan teknis §4.
- **`feature/touchcontrol/*`** — overlay ala Bedrock: joystick/D-pad, jump,
  sneak, sprint, hotbar, gesture kamera. Tema **Nebula** (ungu-biru galaksi,
  glow lembut), **Kosmik** (hitam-bintang, aksen sian), dan Minimal.
  Posisi/ukuran/transparansi per-tombol bisa dikustomisasi & disimpan.
- **`core/perf/PotatoMode.kt` + `core/memory/MemoryGuard.kt`** — profil HP
  kentang: batasi cache UI, matikan blur real-time & animasi berat, batasi
  resolusi background, pause throttle saat unduh/battery saver, dan
  peringatan realistis alokasi RAM JVM.

---

## 4. Catatan Jujur & Teknis: Minecraft Java di Android

Ini bagian terpenting — jangan lewati sebelum menulis kode launch.

1. **Tidak ada JVM desktop di Android.** Android memakai ART (bukan
   OpenJDK desktop), dan Minecraft Java dibangun untuk JVM + LWJGL +
   OpenGL desktop. Axel (sejak v0.9.0) memakai metode PojavLauncher
   secara konkret, bukan tiruan:
   - **JRE17 OpenJDK-Android** resmi PojavLauncherTeam diunduh otomatis
     dari GitHub release ke `filesDir/runtime/jre17/`.
   - **Bridge Pojav** diimpor dari APK PojavLauncher resmi lewat SAF:
     `lib/<abi>/*.so` (termasuk `libpojavexec.so`, `libgl4es_114.so`,
     LWJGL Pojav) diratakan ke `filesDir/runtime/lwjgl-bridge/` dan
     `lwjgl-glfw-classes.jar` ke `runtime/lwjgl-bridge/jars/`.
   - **Mesin peluncur Axel** (`libaxelbridge.so`, C++ di
     `app/src/main/cpp/axel_bridge.cpp`) mengadopsi bridge Pojav untuk
     rendering/input, tetapi mengganti `VMLauncher.launchJVM`/`JLI_Launch`
     dengan mesin sendiri yang lebih ringan: memuat `libpojavexec.so`
     dari thread ART (`JNI_OnLoad` + kelas `org.lwjgl.glfw.CallbackBridge`
     di APK Axel), memuat hanya library inti JRE (libjli/libjava/libverify/
     libjvm), memasang surface lewat `setupBridgeWindow`, lalu membuat JVM
     langsung dengan `JNI_CreateJavaVM` dan memanggil
     `mainClass.main(String[])` lewat JNI — tanpa lapisan java launcher.
     Bila gagal, otomatis jatuh ke VMLauncher Pojav (cadangan setia).
   - Input overlay sentuh dikirim lewat `critical_send_key` /
     `critical_send_cursor_pos` / `critical_send_mouse_button` milik
     `libpojavexec.so`; stdout/stderr JVM masuk logcat `AxelJvm` dan
     `<gameDir>/logs/axel-jvm.log`.
   Yang belum ada di repo ini: uji di perangkat nyata (build lewat GitHub
   Actions, diuji di HP pengguna). Runtime bawaan berisi JRE8 (untuk
   MC ≤ 1.16.5), JRE17 (untuk MC ≤ 1.20.4), dan JRE21 (untuk MC ≥ 1.20.5),
   semuanya offline untuk arm64-v8a (JRE8 dari arsip AngelAuraMC
   `download_jre8`; ABI lain tetap mengunduh otomatis dari rilis resmi).
2. **Performa & kompatibilitas rendahan.** Banyak mod/loader berat,
   shader, dan versi MC terbaru tidak akan jalan mulus di HP low-end;
   beberapa tidak jalan sama sekali (butuh OpenGL 3.2+/4.x murni,
   ekstensi GPU tertentu). Potato Mode mengurangi beban UI launcher,
   tapi tidak mengubah hukum fisika GPU HP kentang.
3. **RAM adalah batas keras.** Alokasi JVM (`-Xmx`) yang terlalu besar
   justru memicu LMK. `MemoryGuard` memvalidasi: alokasi disarankan
   ≤ 50% RAM fisik (dan melihat `memoryClass` bila device membatasi
   heap per-proses). Di HP 3–4 GB, 1–1.5 GB per instance realistis.
4. **YouTube Music / extractor rapuh.** Music Player kini benar-benar
   mengambil lagu dari YouTube Music lewat NewPipeExtractor (pencarian
   music.youtube.com + ekstraksi URL stream audio dinamis, tanpa hardcode
   URL). Ini integrasi **tidak resmi**: endpoint & format stream YouTube
   berubah berkala, dibatasi bot-detection (429/captcha), sebagian lagu
   (Premium/login/usia/wilayah) tidak bisa diputar tanpa akun, dan
   penggunaannya berisiko melanggar Ketentuan Layanan YouTube. Bila
   rusak, perbarui versi NewPipeExtractor di `gradle/libs.versions.toml`;
   logika ekstraksi terpusat di `YtMusicRepository.kt`. Jangan
   meng-hardcode URL stream.
5. **Keamanan & integritas file.** Selalu verifikasi SHA-1 file dari
   Modrinth sebelum dipakai (`files[].hashes.sha1`), unduh via
   streaming ke file temp lalu rename atomik, jangan pernah
   `readBytes()` seluruh JAR mod ke RAM.
6. **Lisensi.** Minecraft adalah milik Mojang/Microsoft; launcher
   pihak ketiga tidak boleh mendistribusikan aset/game-nya. Axel
   mengunduh dari sumber resmi (Mojang launcher CDN / Modrinth)
   atas aksi pengguna.
7. **Native C++/Rust via JNI** hanya untuk hashing/ekstraksi arsip
   besar bila profiling menunjukkan perlu — Kotlin murni dengan
   streaming I/O biasanya sudah cukup dan jauh lebih mudah dirawat.

## Cara menjalankan (Android Studio)

1. Buka folder ini di Android Studio (Hedgehog ke atas), Gradle sync.
2. Pilih device/emulator API 26+ (disarankan 30+), tekan Run `app`.
3. Kode inti di atas terkompilasi mandiri; peluncuran Minecraft memakai
   mesin Axel + bridge Pojav, dan Music Player mengambil audio dari
   YouTube Music lewat NewPipeExtractor (`YtMusicRepository`). Kompilasi
   butuh JitPack (sudah di `settings.gradle.kts`) dan core library
   desugaring; uji end-to-end YouTube Music tetap butuh HP + internet.


## 0.9.5 — Multi-instance
- Menu/tab Minecraft dihapus; sidebar navigasi kini bisa di-scroll vertikal.
- Unduhan versi Mojang (piston-meta v2) pindah ke wizard pembuatan instance (InstanceWizard): pilih versi (cari + filter release/snapshot/old_beta/old_alpha) -> loader kompatibel dari metadata resmi (Fabric/Quilt/Forge/NeoForge via ModLoaderClient) -> nama/RAM/resolusi -> unduh client+assets+libraries terverifikasi SHA-1 dengan resume HTTP Range.
- Tiap instance terisolasi: game/{mods,config,resourcepacks,shaderpacks,saves,screenshots}, loader-profile.json; kelola lewat MANAGE (RAM/Java/resolusi/argumen JVM, Duplicate/Export/Backup/Repair, hapus dengan backup dulu). Launch memakai profil loader + jar mods per-instance.
- Belum dikompilasi/diuji di perangkat pada sesi ini — verifikasi lewat CI GitHub Actions.

## 0.9.24 — Tanpa AOE, UI baru, pemutar musik lokal & Setting
- **Sistem AOE dihapus total**: `core/optimal/*`, `feature/dashboard/*`, `OptimizationEngine` di `AxelApplication`, tombol "Optimalkan (AOE)", thermal/performance monitor, dan log `aoe-optimization.log` sudah tidak ada. `LaunchProfile` kini hanya memvalidasi heap lewat `MemoryGuard` + argumen JVM dasar.
- **Sidebar baru**: Instance, Music, Kontrol, About di paling bawah. Tab Mainkan & Dashboard hilang; Setting pindah ke ikon gear kanan atas. Kata-kata/kutipan dihapus.
- **Panel Mainkan** dibuka dari tombol PLAY instance atau setelah wizard selesai; game baru terbuka setelah status playable (runtime bawaan JRE17/JRE21 + bridge Pojav dipasang otomatis).
- **Setting** berisi Akun/Background, Resolusi Game (preset + lebar/tinggi kustom), Batas FPS (ditulis ke `maxFps` options.txt saat game dimulai), Renderer Grafis (OpenGL ES 3, OpenGL ES 2, Vulkan/Zink eksperimental), dan Kustomisasi Kontrol Sentuh.
- **Kontrol sentuh**: geser tombol di pratinjau untuk memindahkan posisi, tambah/hapus tombol (termasuk CHAT/DROP/F5/ESC), tema/ukuran/transparansi; semua tersimpan di prefs `axel_touch` (ControlPrefs).
- **Music player nyata** (Media3 ExoPlayer): pilih file audio lokal dari perangkat (SAF), playlist + volume tersimpan di prefs `axel_music`, kontrol play/pause/next/prev/seek/volume; musik tetap jalan saat pindah tab.
- **PlayerSkin**: diperbaiki agar menghadap depan dan muat dalam kartu; arah geser diputar (kanan = putar kanan, bawah = menunduk).
- Catatan jujur: perubahan ini hanya lolos cek statis (keseimbangan kurung/string, grep simbol); kompilasi lewat GitHub Actions dan pengujian di HP tetap diperlukan.

## 0.9.26 — Avatar skin akun 3D, tombol Setting responsif, wizard lebih ringkas
- Avatar beranda memakai model 3D basic bertekstur skin Minecraft 64x64. Skin diambil dari skin publik akun bernama player (lookup Mojang, cache 24 jam); bila belum login, nama default Steve, atau lookup gagal → skin Steve bawaan (`assets/skins/steve.png`).
- Tombol gear Setting di kanan atas punya area sentuh 48dp dan respons langsung tanpa delay ripple.
- Popup buat instance tidak lagi meminta RAM & resolusi: RAM dipilih otomatis dari kapasitas perangkat, resolusi/FPS/renderer diatur di Setting.

## 0.9.27 — Perbaikan natives-linux & persiapan runtime otomatis
- Unduhan libraries Mojang kini mengenali library ber-classifier (`natives-linux`) format version.json modern, jadi status “natives linux” ✓ untuk MC 1.20+.
- Panel Mainkan otomatis melengkapi file Mojang yang hilang (client/assets/libraries/natives) dan memasang runtime bawaan walau dibuka manual; tombol “🔧 Perbaiki file otomatis” tersedia bila file belum lengkap.
- Fix kompilasi `AccountSkinLoader`.

## 0.9.28 — Fix import MojangClient di panel Mainkan
- Menambahkan import `MojangClient` yang hilang di `GameLaunchPanel.kt` (penyebab gagal kompilasi CI 0.9.27). Audit statis internal: import, tanda tangan fungsi, simbol JNI, dan keseimbangan kurung semua diverifikasi.

## 0.9.72 — Stabil saat bermain: re-attach surface, singleTask, heap lebih aman

- **Surface dibuat ulang saat kembali dari background**: `GameScreen` memanggil `NativeBridge.updateSurface` (JNI `nativeUpdateSurface` -> `JREUtils.setupBridgeWindow`) setiap permukaan baru dibuat, sama seperti Pojav di `surfaceCreated`. C++ menyimpan GlobalRef surface terbaru sehingga `prepareLaunch` memakai permukaan yang masih hidup bila Activity dibuat ulang saat JVM disiapkan.
- **Sesi game bertahan saat Activity dibuat ulang**: `ActiveGameStore` menyimpan sesi aktif di luar state Compose; `GameScreen` mendeteksi JVM yang sudah berjalan dan hanya menyambung ulang surface (tanpa memanggil `startGame` kedua). Manifest: `MainActivity` memakai `launchMode="singleTask"` + `alwaysRetainTaskState="true"` sehingga membuka ikon launcher mengembalikan ke game yang sedang berjalan.
- **Heap lebih aman dari LMK**: `MemoryGuard.safeMaxHeapMb` dibatasi 40% RAM fisik, rekomendasi 22% (maks 3072 MB), dan lantai minimum tidak bisa melebihi cap; `-Xmx`/`-Xms` dari extra JVM args dibuang agar tidak menimpa heap yang sudah divalidasi.
- Catatan jujur: diverifikasi lewat cek statis + build CI; belum diuji di perangkat.

## 0.9.71 — Audit menyeluruh + perbaikan kecil akun & skin
- Audit statis seluruh kode (46 file Kotlin/Java/C++): keseimbangan kurung/string, validitas 7 XML, referensi manifest/network_security_config/resource, kecocokan simbol JNI dan konstanta InputEvent 1–9, env AXEL_*, import internal, serta pemakaian readBytes/runBlocking/TODO/Thread.sleep. Tidak ada pelanggaran konvensi yang tersisa.
- Fix skin pemain bernama "Steve": AccountSkinLoader tidak lagi langsung memakai skin bawaan untuk nama Steve bila akun punya URL skin atau login Ely.by; hanya nama kosong atau Steve tanpa skinUrl yang memakai skin bawaan.
- Fix migrasi akun: penyimpanan akun lama (axel_ms_account, axel_ely_account, axel_player) dibersihkan setelah migrasi sukses agar token tidak tersimpan ganda atau muncul kembali bila JSON baru rusak.
- Fix avatar setelah refresh: refresh akun saat aplikasi dibuka selalu memicu pemuatan ulang skin di launcher walau data token/profil tidak berubah, dan import lama yang tidak terpakai di MainActivity dibersihkan.
## 0.9.70 — Sistem multi-akun (Microsoft / Ely.by / offline) + perbaikan skin
- **Manajer akun ala PrismLauncher/Pojav**: tombol akun membuka daftar semua akun tersimpan (Microsoft, Ely.by, offline) dengan penanda akun aktif. Akun bisa dipilih untuk peluncuran (Use), di-refresh profil/skin-nya (Refresh skin), atau dihapus (Remove). Menambah akun baru tidak lagi menimpa akun lama; akun baru langsung jadi akun aktif.
- **Tambah akun Microsoft** memakai device code OAuth2 v2 (kode + tombol Copy/Open browser, polling otomatis), **Ely.by** memakai authserver.ely.by dengan dukungan kode 2FA (password tidak pernah disimpan), dan **offline** memakai nama bebas dengan UUID offline deterministik OfflinePlayer:<nama>. Akun lama yang sudah login dimigrasikan otomatis ke penyimpanan baru (axel_accounts).
- **Refresh akun otomatis**: saat aplikasi dibuka dan sebelum game dimulai, token Microsoft/Ely.by diperbarui dan profil Minecraft diambil ulang (nama, UUID, URL skin ACTIVE) sehingga skin dan sesi selalu segar. Sebelum meluncur, token Ely.by di-refresh dan authlib-injector tetap dipasang otomatis; UUID dinormalkan ke format standar 8-4-4-4-12 huruf kecil.
- **Fix skin tidak berubah (launcher & in-game)**: akar masalah avatar selalu Steve adalah URL skin dari Mojang/Ely.by memakai http:// yang diblokir kebijakan cleartext Android (targetSdk 28), respons non-PNG ikut tersimpan, dan cache 24 jam tidak pernah divalidasi ulang. AccountSkinLoader kini menaikkan URL resmi ke https://, memvalidasi tanda tangan PNG sebelum mengganti cache, memakai If-Modified-Since (304 = cache tetap dipakai), dan mencatat kegagalan ke logcat tag AxelSkin. res/xml/network_security_config.xml mengizinkan cleartext hanya untuk host resmi Minecraft/Ely.by.
- **Profil Microsoft**: fetchProfile memilih skin berstatus ACTIVE (bukan sekadar entri pertama) dan menyimpan URL skin https; refreshProfile mengambil ulang profil tanpa login ulang. Avatar launcher memuat ulang paksa setiap login, ganti akun, refresh skin, atau kembali dari game.
- Catatan jujur: lolos cek statis kurung/string; kompilasi lewat GitHub Actions dan pengujian di perangkat (terutama skin in-game pada server online-mode) tetap diperlukan. Bila skin masih belum berubah, kirim logcat tag AxelSkin.
## 0.9.69 — Fix musik in-game: tidak jeda sendiri & sentuhan panel tidak bocor
- **Musik tidak jeda sendiri**: `MusicPlayerController` kini memakai `AudioAttributes` media (`USAGE_MEDIA`/`AUDIO_CONTENT_TYPE_MUSIC`) dengan `handleAudioFocus=false` dan `handleAudioBecomingNoisy=false`, jadi ExoPlayer tidak berhenti saat game/OpenAL mengambil alih fokus audio atau saat audio terganggu. Buffer ExoPlayer diatur lebih kecil (5–15 dtk) agar cepat pulih saat HP sibuk menjalankan Minecraft.
- **Auto-pulih stream**: bila stream gagal (URL YouTube kedaluwarsa/jaringan putus), controller me-resolve ulang URL baru dan melanjutkan dari posisi terakhir (maksimal 3 percobaan dengan jeda), bukan langsung berhenti; error dicatat ke `logs/axel-music.log`. Status buffering ditampilkan ("Buffering…") dan tombol putar/jeda tetap bisa menjeda saat buffering.
- **Panel musik menelan sentuhan**: tombol musik dan panel pencarian/volume tidak lagi meneruskan sentuhan ke overlay kontrol, kamera, atau GUI Minecraft di belakangnya; gesture overlay & kamera kini mensyaratkan event belum dikonsumsi (`requireUnconsumed = true`). Keyboard pencarian ditutup saat panel ditutup.
- **Mitigasi force close**: `android:largeHeap="true"` di manifest (NewPipeExtractor + ExoPlayer berbagi heap dengan launcher), volume/posisi tombol musik disanitasi agar nilai NaN/tak terhingga tidak membuat crash, dan uncaught exception Java/Kotlin dicatat ke `<storageRoot>/logs/axel-java-crash.txt` sebelum crash diteruskan ke handler sistem.
- Catatan jujur: akar force close di perangkat belum terkonfirmasi (belum ada log dari HP); perubahan ini perbaikan nyata + mitigasi. Kirim `logs/axel-java-crash.txt` / `logs/axel-music.log` bila masih terjadi. Lolos cek statis; kompilasi lewat GitHub Actions dan pengujian di HP tetap diperlukan.

## 0.9.68 — Tombol Keyboard default yang tetap tampil di menu
- Tombol kontrol **Keyboard** ditambahkan ke kontrol default (baris atas, di antara Debug F3 dan Perspective F5, ikon keyboard). Menekannya membuka/menutup keyboard virtual Android; tombol menyala saat keyboard aktif.
- Tombol Keyboard **tetap tampil di menu** Minecraft (bukan hanya in-game) sehingga kolom teks seperti Create New World, Edit Server, atau pencarian bisa diisi; di dalam game tetap mengikuti daftar fitur yang aktif.
- Ketikan diteruskan ke game lewat bridge native: karakter lewat event baru `TYPE_CHAR` (9), Backspace sebagai tombol GLFW 259 + char, Enter sebagai tombol GLFW 257 lalu keyboard ditutup. Back saat keyboard terbuka hanya menutup keyboard, tidak keluar game.
- Implementasi memakai EditText tak terlihat (pola `TouchCharInput` Pojav) di dalam layar game; window memakai `SOFT_INPUT_ADJUST_NOTHING` sehingga keyboard muncul tanpa mengubah ukuran permukaan game.
- `ControlPrefs` naik ke versi 7: tata letak & fitur lama direset sekali agar tombol Keyboard muncul di posisi default.
- Catatan jujur: lolos cek statis; kompilasi lewat GitHub Actions dan pengujian di HP tetap diperlukan.

## 0.9.67 — Klik kiri/kanan, keluar inventory, hotbar sesuai aslinya, fullscreen penuh
- Tombol **Attack (klik kiri)** dan **Interact (klik kanan)** kembali tampil di overlay kontrol in-game.
- Setelah masuk dunia, saat inventory/GUI terbuka tombol **Inventory** dan **Pause** tetap tampil sehingga inventory selalu bisa ditutup; di menu utama overlay tetap tersembunyi.
- Zona ketuk hotbar disamakan dengan hotbar Minecraft asli (182×22 GUI px × GUI scale, menempel di bawah-tengah) sehingga mengetuk slot 4 memilih slot 4.
- Game kini dirender langsung di window Activity (tanpa Dialog terpisah) dengan mode cutout penuh dan edge-to-edge, menghilangkan celah hitam di tepi layar.
- Mitigasi game keluar sendiri: Activity tidak dibuat ulang saat konfigurasi berubah (configChanges lengkap + non-resizeable), dan JVM tidak lagi mengunci separuh heap di RAM sejak awal (-Xms kecil) untuk mengurangi risiko dibunuh sistem.

## 0.9.66 — Kontrol sentuh hanya muncul di dalam game, PLAY langsung main
- Overlay kontrol (joystick, tombol, hotbar) kini hanya tampil saat **in-game**; di menu/GUI Minecraft kontrol disembunyikan sehingga tombol menu bebas disentuh.
- Saat keluar dari mode in-game (mis. membuka pause/inventory), semua tombol yang masih tertahan otomatis dilepas agar tidak ada key stuck.
- **Menu Mainkan dihapus**: menekan PLAY atau selesai membuat instance kini langsung memasang yang kurang lalu membuka game (hanya indikator "Starting Minecraft…"); setelah keluar game kembali ke daftar instance. Bila gagal, tampil pesan error dengan tombol Retry/Back.
- Catatan jujur: lolos cek statis; kompilasi lewat GitHub Actions dan pengujian di HP tetap diperlukan.

## 0.9.65 — Resolusi slider 40%–100% fullscreen anti-gepeng, tombol menu tidak terblokir
- **Resolusi manual diganti slider**: kartu Game Resolution di Setting kini berisi Slider kiri-kanan **40%–100%** dengan label persen dan ukuran render efektif; preset resolusi dan input tinggi manual dihapus. Nilai disimpan sebagai `resolutionPercent`.
- **Selalu fullscreen dan tidak gepeng**: ukuran render dihitung dari ukuran layar fisik penuh (termasuk area yang biasanya dipotong status/nav bar) lalu lebar & tinggi diskalakan dengan persen yang sama, sehingga rasio aspek selalu mengikuti layar. Surface tetap memenuhi layar penuh; hanya buffer render yang diperkecil.
- **Tombol Create New World / Cancel bisa ditekan**: zona transparan ketuk-hotbar di bawah-tengah layar sebelumnya menangkap sentuhan di menu. Sekarang zona itu hanya aktif saat in-game; di menu sentuhan langsung diteruskan ke tombol GUI Minecraft.
- Catatan jujur: lolos cek statis; kompilasi lewat GitHub Actions dan pengujian di HP tetap diperlukan.

## 0.9.64 — Fix login Microsoft, skin ikut ter-update, login Ely.by, hapus Import .zip
- **Login Microsoft diperbaiki**: memakai alur device code OAuth2 v2 resmi (`login.microsoftonline.com/consumers/oauth2/v2.0/devicecode` + `/token`) dengan client ID publik `c36a9fb6-4f2a-41ff-90bd-ae7cc92031eb` dan scope `XboxLive.SignIn XboxLive.offline_access`; XBL mencoba `d=` lalu `t=` dengan header `x-xbl-contract-version: 1`; XSTS memakai header yang sama; login Minecraft mencoba `/launcher/login` lalu fallback `/authentication/login_with_xbox`. Tombol Open browser membuka `verificationUriComplete`.
- **Skin/avatar ikut ter-update setelah login**: `AccountSkinLoader` memuat langsung URL skin dari profil Microsoft atau Ely.by (`skinsystem.ely.by`), lalu lookup Mojang untuk akun offline; cache dibersihkan saat login/ganti akun/offline dan `PlayerSkin` memuat ulang otomatis.
- **Login Ely.by**: form username/email + password (mendukung kode 2FA TOTP) di dialog akun; kredensial dikirim ke `authserver.ely.by`; hanya token yang disimpan (password tidak pernah disimpan). Saat bermain, authlib-injector resmi diunduh + diverifikasi SHA-256 lalu dipasang sebagai `-javaagent:<jar>=ely.by`. Akun Microsoft/Ely.by/offline saling eksklusif.
- **Tombol Import .zip di tab Instance dihapus**.
- Catatan jujur: lolos cek statis; kompilasi lewat GitHub Actions dan pengujian login di HP dengan akun asli tetap diperlukan.

## 0.9.63 — Deteksi menu vs in-game, hapus tombol klik kiri/kanan, auto-hide status/nav bar
- **Deteksi menu vs game ringan**: status grab kursor GLFW dari Minecraft (via `CallbackBridge.onGrabStateChanged`) dibaca untuk membedakan menu/GUI dan in-game.
- **Di menu bisa klik**: sentuhan langsung menggerakkan kursor ke titik sentuh lalu klik kiri; geser jari menarik kursor dengan tombol kiri tertahan sehingga semua tombol, slider, dan daftar GUI Minecraft terjangkau.
- **Di game tidak bisa klik**: geser jari hanya memutar kamera; ketukan tidak pernah mengklik. Tombol overlay Attack/Interact (klik kiri/kanan) dihapus.
- **Status bar & navbar otomatis tersembunyi** (immersive sticky) di launcher dan saat bermain, serta otomatis disembunyikan lagi bila sempat muncul.
- Catatan jujur: perubahan lolos cek statis; kompilasi lewat GitHub Actions dan pengujian di HP tetap diperlukan.

## 0.9.62 — Fix ketukan tombol menu Minecraft
- **Ketuk layar = klik kiri di posisi ketuk**: ketukan singkat di area layar kini memindahkan kursor ke titik ketuk lalu mengklik kiri, jadi tombol menu Minecraft (Singleplayer, Multiplayer, Settings, dll) bisa langsung disentuh. Geser jari tetap memutar kamera, dan tombol overlay Attack/Interact tetap berfungsi untuk klik kiri/kanan di posisi kursor.
- Catatan jujur: perubahan lolos cek statis; kompilasi lewat GitHub Actions dan pengujian di HP tetap diperlukan.

## 0.9.61 — Ikon aplikasi baru terinspirasi sketsa AX
- **Ikon baru**: huruf kapital "AX" merah bergradien di atas kartu slate gelap dengan bingkai merah tipis (varian legacy, round, dan adaptive foreground 108dp), terinspirasi logo "AX" tulisan tangan pengguna. Latar adaptive memakai gradient gelap (#32404C -> #131920) di `drawable/ic_launcher_background.xml`.
- Catatan jujur: perubahan lolos cek statis; kompilasi lewat GitHub Actions dan pengujian di HP tetap diperlukan.

## 0.9.60 — Kontrol default baru, kamera saat menahan tombol, dan OptiFine
- **Kontrol default baru**: ESC, F3, F5, Command (/), joystick, klik kiri (Attack), klik kanan (Interact), lompat, jongkok, dan inventori tampil otomatis (migrasi sekali jalan untuk pengguna lama). Sprint, D-pad, gestur kamera, Chat, dan Drop tetap tersedia sebagai tombol opsional.
- **Editor kontrol layar penuh**: kartu atas bisa di-Minimize/Expand, tombol **Add button** membuka daftar semua tombol (tampilkan/sembunyikan) plus pembuat tombol kustom keybind.
- **Joystick**: warna, ukuran, dan bingkai tidak berubah lagi saat joystick sedang dipakai.
- **Kamera sambil menahan tombol**: tahan tombol kontrol (mis. Attack/Interact) lalu geser jari — kamera ikut berputar sementara tombol tetap ditekan, memudahkan aim/mining; jari kedua yang menggeser area layar juga tetap memutar kamera.
- **OptiFine**: opsi **OptiFine** di wizard instance (daftar rilis resmi optifine.net, unduh installer resmi, ekstrak launchwrapper-of, profil launchwrapper + `OptiFineTweaker`). Catatan jujur: shader/performa OptiFine mungkin belum bekerja di Pojav/GL4ES; Modrinth mod tidak didukung di instance OptiFine.
- Catatan jujur: perubahan lolos cek statis; kompilasi lewat GitHub Actions dan pengujian di HP tetap diperlukan.

## 0.9.59 — Klik kiri/kanan hanya melalui tombol kontrol
- Area layar kamera kini hanya memutar kamera; ketuk atau tahan layar tidak lagi mengklik.
- Klik kiri hanya lewat tombol kontrol **Attack** dan klik kanan hanya lewat **Interact** (bisa diaktifkan/diatur di tab Kontrol).
- Catatan jujur: perubahan lolos cek statis; kompilasi lewat GitHub Actions dan pengujian di HP tetap diperlukan.

## 0.9.58 — Kamera sentuh gaya Pojav, resolusi selalu fullscreen, tombol musik bisa digeser
- Kamera di dalam game kini memakai delta relatif gaya Pojav: menggeser layar memutar kamera tanpa ikut menekan tombol serangan.
- Bar status/Exit di bagian atas layar dihapus. Saat game selesai/keluar normal, layar otomatis kembali ke launcher.
- Resolusi hanya diatur di tab Setting dan selalu fullscreen: tinggi mengikuti pilihan, lebar mengikuti rasio layar perangkat.
- Tombol musik di dalam game bisa digeser ke posisi mana pun dan posisinya diingat.
- Catatan jujur: perubahan ini lolos cek statis; kompilasi lewat GitHub Actions dan pengujian di HP tetap diperlukan. Keluar paksa/crash JVM masih menutup proses aplikasi (batasan satu JVM per proses).

## 0.9.57 — Fix JRE8 `libnet.so not found` (pemuatan library JRE)
- Penyebab crash JRE8 saat `System.loadLibrary("nio")`: library JRE dimuat sekali jalan dalam urutan acak, padahal `libnio.so` butuh `libnet.so`, `libnet.so` butuh `libjava.so`/`libjvm.so`, dan `libjava.so` butuh `libverify.so` + `libjvm.so`. Library yang dependensinya belum termuat gagal di-preload dan tidak dicoba lagi.
- Sekarang library inti dimuat berurutan sesuai dependensi (libjvm dulu, lalu libverify, libjava, libzip, libnet, libnio, dst.) dan library yang gagal dicoba ulang di putaran berikutnya; kegagalan dicatat di logcat tag `AxelBridge`.
- Mesin Axel (`loadMinimalJreLibs`) juga memuat libnet/libnio/libzip setelah libjava; libfreetype dari bridge di-preload sebelum library JRE.
- Catatan jujur: belum dikompilasi/diuji di perangkat sampai CI hijau.

## 0.9.56 — Ikon aplikasi baru (logo AX)
- Ikon launcher diganti dengan logo "AX" merah di kotak gelap: PNG mipmap untuk semua densitas (48–192 px), ikon bulat, dan adaptive icon Android 8+ (background merah #F44336 + foreground logo) di `mipmap-anydpi-v26`.
- Vektor lama `drawable/ic_launcher.xml` dihapus; manifest memakai `@mipmap/ic_launcher` dan `@mipmap/ic_launcher_round`.

## 0.9.55 — Fix kompilasi tombol kustom keybind
- Menghapus import `nativeKeyEvent` yang tidak valid di `ControlPanel.kt` (properti anggota `KeyEvent`), penyebab gagal kompilasi CI 0.9.54.

## 0.9.54 — Tombol kustom dengan keybind

- Bagian **Custom buttons (keybind)** di panel Kontrol (tab Kontrol & Setting): `Add button` membuka dialog label (opsional) + keybind.
- Keybind bisa ditangkap dari keyboard fisik (dipetakan ke keycode GLFW) atau dipilih dari daftar preset (Space, Shift/Ctrl/Alt, F1–F12, A–Z, 0–9, panah, Ins/Del, dll.).
- Tombol kustom tampil di overlay game, bisa digeser di pratinjau/editor layar penuh dan diatur ukurannya; saat ditekan/dilepas keybind dikirim ke game (KEY_DOWN/KEY_UP).
- Maksimal 12 tombol kustom, disimpan di prefs `axel_touch` bersama tema kontrol.
- Catatan jujur: lolos cek statis (kurung/string seimbang), belum dikompilasi/diuji di perangkat sampai CI hijau.

## 0.9.53 — Fix kompilasi impor modpack (tipe daftar file)
- Tipe `work` di `LocalModpack.installLocalPack` dibetulkan menjadi `ArrayList<Pair<ZipEntry, File>>` (penyebab gagal kompilasi CI 0.9.52).

## 0.9.52 — Fix kompilasi impor modpack
- Menambahkan import `java.util.zip.ZipEntry` yang hilang di `LocalModpack.kt` (penyebab gagal kompilasi CI 0.9.51).

## 0.9.51 — Impor modpack dari file (beberapa format)

- **Tombol Import file di dialog Modpack**: buka file modpack dari penyimpanan perangkat. Format yang dikenali otomatis:
  - **Modrinth (.mrpack)** — versi Minecraft, modloader, dan versi loader dibaca dari `modrinth.index.json`; file mods/resourcepacks diunduh dengan verifikasi SHA-1 + overrides.
  - **CurseForge modpack (.zip)** — versi Minecraft + loader dibaca dari `manifest.json`; folder `overrides/` (termasuk `overrides/mods`) dipasang. Catatan jujur: daftar file ID CurseForge tidak diunduh otomatis (API CurseForge butuh key) — mod yang belum ada bisa ditambah dari tab Mod.
  - **MultiMC / Prism export (.zip)** — komponen `mmc-pack.json` (atau `patches/*.json`) + `instance.cfg` dibaca; isi `minecraft/`/`.minecraft/` (mods, config, resourcepacks, saves, dst.) disalin ke folder game instance.
  - **Zip mods/overrides biasa** — tanpa manifest; pilih versi Minecraft, modloader (Fabric/Quilt/Forge/NeoForge), dan versi loader sendiri.
- **Layar konfigurasi impor**: menampilkan format, jumlah file konten, dan peringatan jujur; versi MC + loader yang terdeteksi dari file dipakai sebagai default (versi loader terdeteksi diprioritaskan, tetap bisa lanjut meski metadata loader gagal diambil); nama instance bisa diubah; ringkasan sebelum **INSTALL MODPACK**.
- Minecraft resmi + loader tetap diunduh/dipasang seperti biasa; isi modpack lokal diekstrak secara streaming dengan proteksi path traversal, lalu file impor sementara di cache dihapus setelah berhasil.
- Catatan jujur: perubahan lolos cek statis (kurung/string seimbang), belum dikompilasi/diuji di perangkat sampai CI hijau.

## 0.9.50 — Modpack jadi tombol sendiri + pilih versi & modloader

- **Tombol Modpack di tab Instance**: di sebelah tombol **+** kini ada tombol **Modpack** (ExtendedFAB ikon paket). Wizard New Instance kembali fokus membuat instance vanilla/loader; seluruh alur Modpack pindah ke dialog khusus `ModpackDialog.kt`.
- **Jelajah modpack Modrinth**: pencarian, filter loader (Any/Fabric/Quilt/Forge/NeoForge), filter versi Minecraft dari manifest resmi Mojang, daftar teratas berdasarkan unduhan, kartu dengan ikon/penulis/deskripsi/chip loader & versi MC/jumlah unduhan, dan tombol **Load more**.
- **Pilih versi, versi Minecraft, dan modloader**: setelah memilih modpack, pilih versi modpack (bisa difilter versi MC + loader), lalu pilih versi Minecraft yang didukung versi tersebut, lalu modloader (Fabric/Quilt/Forge/NeoForge; Fabric diutamakan) beserta versi loader yang cocok (terbaru sebagai default). Ringkasan menampilkan pilihan sebelum **Install Modpack**.
- **`.mrpack` benar-benar dipasang**: `modrinth.index.json` dibaca, file client diunduh streaming dengan verifikasi SHA-1 + resume `.part`, file yang sudah ada dengan ukuran sama dilewati, lalu `overrides/` dan `client-overrides/` disalin ke folder game instance (path traversal ditolak). Versi modpack yang dipilih dipakai persis lewat `downloadModpackVersionFile`.
- Catatan jujur: perubahan lolos cek statis (kurung/string seimbang), belum dikompilasi/diuji di perangkat sampai CI hijau.

## 0.9.49 — JRE8 offline, fix Fabric, dan log crash yang dapat disalin

- **JRE8 dibundel offline**: arsip JRE8 arm64 (AngelAuraMC, Java 8u482) kini ikut di dalam APK di `assets/pojav-runtime/jre8/arm64.tar.xz` dan diekstrak otomatis ke `runtime/jre8/` bersama JRE17/JRE21 dan bridge Pojav (marker runtime dinaikkan ke `.bundled-pojav-v3`). Perangkat arm64 tidak perlu internet untuk semua JRE; ABI lain tetap memakai unduhan otomatis.
- **Fix crash Minecraft 1.20 + Fabric**: jar mod di `game/mods` tidak lagi dimasukkan ke classpath JVM saat instance memakai loader — Fabric/Quilt/Forge/NeoForge kini membaca sendiri folder `game/mods` dan me-remap/menyisipkan mod lewat Knot/Mixin (sebelumnya mod dimuat mentah oleh app classloader tanpa remapping sehingga game keluar sendiri). Peringatan jujur ditambahkan untuk Forge/NeoForge (prosesor installer tidak dijalankan di Android).
- **Paritas peluncuran Pojav**: library utama `org.lwjgl*` Mojang ikut classpath setelah `lwjgl-glfw-classes.jar` (fork Pojav tetap paling depan), opsi JVM `-Djna.tmpdir`, `-Dorg.lwjgl.system.SharedLibraryExtractPath`, `-Dio.netty.native.workdir`, `-Dminecraft.launcher.brand/version` ditambahkan, dan argumen `--clientId` / `--xuid` diteruskan.
- **Log crash yang dapat disalin**: setiap kegagalan peluncuran/JVM menulis laporan crash berisi waktu, kode keluar/alasan, dan ekor `axel-jvm.log` ke `<gameDir>/logs/axel-crash.txt` (native) atau `<storage>/logs/axel-last-exit.txt` (exit hook). Panel Mainkan menampilkan kartu **Last game crash log** dengan tombol **Copy log** dan **Dismiss**.
- Catatan jujur: perubahan lolos cek statis (kurung/string seimbang), belum dikompilasi/diuji di perangkat sampai CI hijau. Bila 1.20 masih keluar, tempel isi **Copy log** agar penyebabnya terlihat.

## 0.9.48 — Fix Minecraft 1.12 keluar sendiri & ukuran instance 0.0 MB

- **Java 8 untuk Minecraft lama**: MC ≤ 1.16.5 (termasuk 1.12) ditulis untuk Java 8. Aplikasi kini mengunduh **JRE8 Android** otomatis (per-ABI: arm64/arm/x86_64/x86, dari rilis `AngelAuraMC/angelauramc-openjdk-build` tag `download_jre8` ke `runtime/jre8/`) saat `version.json` meminta Java ≤ 8, dan memilih JVM sesuai kebutuhan versi (JRE8 / JRE17 / JRE21).
- **Peluncuran versi lama**: library `org.lwjgl*` Mojang tidak lagi dimasukkan ke classpath (Pojav sudah membawa LWJGL fork + kompatibilitas LWJGL2 di `lwjgl-glfw-classes.jar`), dan argumen game versi lama kini diambil dari `minecraftArguments` dengan placeholder `${...}` yang diganti dengan benar.
- **Size 0.0 MB**: pil ukuran instance kini menjumlahkan folder instance + file Minecraft bersama (`<versi>`, `assets`, `libraries`) yang dipakai versi tersebut.
- Runtime bawaan `assets/pojav-runtime` (JRE17/JRE21 + bridge arm64-v8a) tetap dibundel utuh. Catatan jujur: perubahan lolos cek statis, belum dikompilasi/diuji di perangkat sampai CI hijau.

## 0.9.47 — Penghematan ukuran & pembersihan kode mati

- Menghapus file yang tidak dipakai: `MusicStreamResolver.kt` dan `DownloadQueue.kt`.
- Menghapus dependency yang tidak dipakai: `androidx.navigation:navigation-compose` dan `androidx.media3:media3-session`.
- Build debug kini memakai R8 + resource shrinking (`isMinifyEnabled = true`, `isShrinkResources = true`) sehingga APK debug lebih kecil; keep rule serialisasi untuk kontrol overlay dan profil loader ditambahkan agar aman.
- Helper `labelFor` yang tak terpakai di `TouchOverlay.kt` dihapus.
- Runtime bawaan `assets/pojav-runtime` (JRE17/JRE21 + bridge arm64-v8a) tetap dibundel utuh — tidak dihapus dan tidak diekstrak dari APK Pojav.

## 0.9.46 — UI berbahasa Inggris, ikon minimalis, hotbar langsung bisa diketuk
- **Semua teks yang dilihat pengguna kini berbahasa Inggris**: UI, pesan error, notifikasi unduhan, dan status bridge native (`STARTING:`, `PREPARING:`, `LOADING_JVM:`, `CREATING_JVM:`, `RUNNING:`, `FINISHED:`, `FAILED:`, `NOT_AVAILABLE:`, `ALREADY_RUNNING:`, `FALLBACK:`, `Ready.`).
- **Semua emoji UI diganti ikon vektor minimalis** buatan sendiri (`MinimalIcon` / `IconLabel` di `feature/ui/MinimalIcons.kt`), tanpa dependensi ikon tambahan.
- Teks "geser untuk memutar", paragraf RAM/resolusi/FPS di wizard, dan disclaimer YouTube Music dihapus.
- Kontrol overlay **FLY** dan **HOTBAR** dihapus; hotbar Minecraft kini bisa **diketuk langsung** di bagian bawah-tengah layar (zona transparan 9 kolom memetakan ketukan ke slot 1–9).
- Catatan: lolos cek statis, belum dikompilasi/diuji di perangkat sampai CI hijau.

## 0.9.45 — Manage instance dirapikan + hapus benar-benar menghapus data Minecraft
- **Hapus instance kini benar-benar menghapus**: seluruh folder instance dibersihkan dari disk (mods, saves, config, resourcepacks, shaderpacks, screenshots, modpacks, loaderlibs, backups, exports, metadata) dan error dilaporkan jujur bila masih ada file tersisa. Backup otomatis yang dulu dibuat di dalam folder ikut terhapus dihapus — kini backup **opsional** dan disimpan di `instances/_backups/` sebelum penghapusan.
- Bila tidak ada instance lain yang memakai versi Minecraft yang sama, dialog hapus menawarkan **menghapus juga file Minecraft bersama** untuk versi itu (client.jar, json, natives; plus assets/libraries jika tidak ada instance lain sama sekali).
- **Struktur Manage dirapikan**: header dengan pil status, ringkasan RAM/Mod/Ukuran data, lalu seksi berkartu — Konfigurasi Peluncuran, Data & Arsip (hitungan item folder, Duplicate, Backup, Export, Repair), dan Zona Berbahaya.
- Catatan: lolos cek statis, belum dikompilasi/diuji di perangkat sampai CI hijau.

## 0.9.44 — Wizard instance: daftar modpack bergambar + loader yang tidak didukung disembunyikan
- Daftar modpack Modrinth kini menampilkan **ikon + nama + deskripsi** (Coil `AsyncImage`).
- Pilihan **LOADER** mengikuti versi Minecraft yang dipilih: loader yang tidak punya versi resmi untuk versi MC itu (mis. Fabric untuk MC lama, Forge/NeoForge yang tidak mendukung) **dihapus dari pilihan**; bila loader terpilih jadi tidak didukung, otomatis kembali ke Vanilla. Bila pemeriksaan gagal karena jaringan, opsi tetap tampil dengan catatan jujur.
- Catatan: lolos cek statis, belum dikompilasi/diuji di perangkat sampai CI selesai.

## 0.9.43 — Fix kompilasi aplikasi + diagnostik CI
- Perbaikan kompilasi: `AxelApplication` kini mengimpor `net.kdt.pojavlaunch.ExitActivity` alih-alih memanggil nama penuh (sebelumnya gagal `Unresolved reference 'net'` sehingga build 0.9.41/0.9.42 merah di CI).
- Workflow CI menampilkan baris error kompilasi sebagai anotasi dan menyimpan `build.log` saat build gagal; APK debug tetap diunggah bila build sukses.

## 0.9.42 — Sidebar Mod: cari & unduh mod + dependensi
- **Tab Mod di sidebar** (ikon kotak-plus): cari mod di Modrinth, pilih instance tujuan (Fabric/Quilt/Forge/NeoForge; instance Vanilla ditolak dengan pesan jujur), lalu unduh mod beserta **dependensi wajib** yang cocok dengan versi Minecraft + loader instance.
- **Resolusi dependensi**: dependensi `required` ditelusuri rekursif (dikunci `version_id` bila kompatibel, fallback versi kompatibel terbaru), duplikat/siklus dicegah, dependensi opsional tidak diunduh otomatis dan dilaporkan, dependensi tanpa versi cocok dicatat sebagai peringatan.
- **Seluruh panel bisa di-scroll** (satu `LazyColumn`): pemilih instance, pencarian (hasil difilter sesuai versi MC + loader), daftar unduhan dengan progres per file + tombol Batalkan, hasil pencarian, dan daftar mod terpasang di instance terpilih.
- File diunduh streaming + verifikasi SHA-1 ke `game/mods` instance (file .part dipertahankan saat batal, file identik yang sudah ada dilewati), lalu jumlah mod instance di-refresh.
- Catatan jujur: perubahan lolos cek statis, **belum dikompilasi/diuji di perangkat**; sumber Modrinth tidak resmi dan butuh internet.

## 0.9.41 — Perbaikan game force close (keluar sendiri)
- **Penyebab utama**: library peluncur Pojav memanggil prosedur keluar (`nominal_exit`) saat JVM berhenti/abort, tetapi data yang dibutuhkannya (`setupExitMethod` + kelas `ExitActivity`) belum pernah dipasang oleh Axel, sehingga aplikasi langsung tertutup tanpa pesan.
- **Perbaikan**: kelas stub `net.kdt.pojavlaunch.ExitActivity` (mencatat kode keluar ke logcat `AxelExit` + `filesDir/logs/axel-exit.txt`), exit trap + exit hook Pojav (`libbytehook.so`/`libexithook.so`) dipasang sebelum JVM, renderer GL/OpenAL di-preload seperti Pojav, ukuran jendela awal dikirim ke bridge, argumen & environment peluncuran dilengkapi (locale, timezone, path Minecraft/akun, `resolv.conf`, env Mesa/zink, PATH), `client.jar` diletakkan di belakang library seperti Pojav, `archLib` mengikuti JVM yang dipakai, dan `options.txt` kini ditulis `fullscreen:off` + `overrideWidth/overrideHeight` sesuai Setting.
- **Layar game**: permukaan disetel ke resolusi Setting (`setFixedSize`); tombol **Keluar** saat JVM masih berjalan kini meminta konfirmasi **Tutup Paksa** (karena JVM hanya bisa dijalankan sekali per proses) alih-alih menutup surface yang masih dipakai game.
- Catatan jujur: perubahan baru lolos cek statis, belum dikompilasi/diuji di perangkat. Bila masih tertutup, kirim logcat tag `AxelBridge`, `AxelJvm`, `AxelExit`, `AndroidRuntime` atau file `logs/axel-jvm.log`.

## 0.9.40 — Pencarian lagu di dalam game
- Panel `♪` di layar game kini punya **kotak pencarian lagu/artis** + tombol **Cari**; hasil YouTube Music tampil di daftar pendek dan bisa langsung diputar (▶) atau ditambahkan ke playlist (＋).
- Catatan jujur: belum dikompilasi/diuji di perangkat.

## 0.9.39 — Kontrol musik di dalam game
- Selama bermain, tombol `♪` di kanan atas layar game membuka panel mini-player: **⏮ ganti ke lagu sebelumnya**, **▶/⏸ putar-jeda**, **⏭ lagu berikutnya**, **⏹ berhenti**, slider posisi lagu, dan slider volume.
- Pemutaran tetap memakai YouTube Music seperti di tab Music; playlist tersimpan di prefs `axel_music`.
- Catatan jujur: belum dikompilasi/diuji di perangkat.

## 0.9.38 — Fix kompilasi 0.9.37
- Memperbaiki helper ikon `poly` di `TouchOverlay.kt` agar menerima daftar koordinat `vararg Float`; error `Argument type mismatch` pada ikon Attack/Jump/Sneak/Fly hilang.

## 0.9.37 — Perbaikan peluncuran, kontrol gaya Bedrock, Music scrollable, skin Steve resmi
- **Peluncuran**: default engine diganti ke VMLauncher Pojav asli (JLI_Launch + `-cp` standar) untuk mengatasi "GAGAL: kelas utama net.minecraft.client.main.Main tidak ditemukan di classpath"; mesin Axel tetap tersedia sebagai opt-in (`AXEL_ENGINE=axel`).
- **Overlay kontrol** mengikuti gambar referensi: joystick kotak besar di kiri, tombol ikon **Sprint (>>)**, **Attack (pedang)**, **Jump (↑)**, **Sneak (↓)**, **Interact (bidik)** di kanan, hotbar **1–9** di bawah. Joystick/d-pad kini benar-benar menggerakkan W/A/S/D, Attack = klik kiri mouse, Interact = klik kanan mouse (event mouse baru di bridge). Tombol lama (Fly, Inventory, D-Pad, dll) tetap ada dan bisa diaktifkan lewat menu Kontrol.
- **Editor kontrol**: tombol langsung mengikuti jari saat digeser (tanpa menunggu touch slop), tidak direbut scroll, dan posisi tidak lagi "macet" karena closure tema basi.
- **Music Player** kini bisa di-scroll seluruhnya; daftar hasil & playlist punya area gulir sendiri sehingga tetap terjangkau di layar landscape pendek.
- **Skin Steve** bawaan diganti dengan skin resmi 64×64 sesuai gambar.
- Catatan jujur: belum dikompilasi/diuji di perangkat.

## 0.9.36 — Bar progres unduhan di bawah layar
- Selama unduhan Minecraft berjalan, muncul **bar progres di bagian bawah layar** (berlaku di semua tab, walau popup wizard ditutup): fase unduhan, progress bar, persentase, dan tombol **Batalkan**. Setelah selesai/gagal/dibatalkan bar tetap tampil dengan tombol **Tutup**; daftar instance otomatis diperbarui saat unduhan selesai. Bar hanya disembunyikan saat bermain (GameScreen fullscreen).
- Catatan jujur: belum dikompilasi/diuji di perangkat.

## 0.9.35 — Unduh di latar belakang, lebih cepat, simpan di Android/data
- Unduhan Minecraft (client, assets, libraries, loader, modpack) kini berjalan di **foreground service** dengan notifikasi progres di channel **Unduhan Minecraft** — tetap berjalan saat popup ditutup, aplikasi di-minimize, atau layar mati. Bila wizard dibuka lagi saat unduhan masih berjalan, langkah unduh langsung tampil; tombol **Batalkan unduhan** menyimpan file `.part` agar bisa dilanjutkan.
- Unduhan lebih cepat: aset Mojang diunduh paralel 12 worker dan libraries 8 worker, koneksi ulang otomatis hingga 3x dengan resume HTTP Range, pool koneksi OkHttp diperbesar.
- File Minecraft dan semua instance kini disimpan di **Android/data/com.axel.launcher/files/** (`minecraft/`, `instances/`) sehingga terlihat lewat file manager; data lama dipindahkan otomatis sekali saat pertama buka. Runtime JRE/.so tetap di penyimpanan internal aplikasi agar eksekusi native andal.
- Android 13+ meminta izin notifikasi saat mulai unduh (opsional; unduhan tetap jalan walau ditolak). Catatan jujur: belum dikompilasi/diuji di perangkat.

## 0.9.34 — Login akun Minecraft Microsoft (online)
- Tombol **👤 Login** sekarang membuka dialog akun: **Login dengan Microsoft** menampilkan kode 8 karakter + tombol salin/buka browser, lalu otomatis menunggu hingga login selesai di halaman Microsoft. Alur: device code Live Connect (`login.live.com`, client ID publik launcher `00000000402b5328`) → token MSA + refresh token → Xbox Live → XSTS → `login_with_xbox` → profil Minecraft. Galat diterjemahkan ke bahasa Indonesia (tidak punya Minecraft Java, belum punya akun Xbox, akun anak, wilayah, banned, kode kedaluwarsa, dll.).
- Token disimpan lokal di prefs `axel_ms_account` dan di-refresh otomatis saat aplikasi dibuka atau sebelum game dimulai; peluncuran memakai username, UUID, token asli, dan `--userType msa`. Bila belum login Microsoft, akun offline lama tetap dipakai (accessToken 0).
- Sidebar, avatar, dan Setting menampilkan nama akun Microsoft; ada tombol **Keluar dari Microsoft** dan opsi “Pakai akun offline”. File baru: `feature/account/MicrosoftAuth.kt`, `feature/account/MicrosoftLoginDialog.kt`.
- Catatan jujur: belum dikompilasi/diuji di perangkat; integrasi ini tidak resmi dan bisa berhenti bila Microsoft mengubah layanannya.

## 0.9.33 — Pembersihan teks UI
- Teks penjelasan panjang yang tidak perlu dipangkas di About, panel Mainkan, layar gagal GameScreen, Music, Kontrol, Setting, dan dialog login. Pesan status/error penting tetap dipertahankan.

## 0.9.32 — Fix import ColorDrawable
- Import `ColorDrawable` dibetulkan ke `android.graphics.drawable.ColorDrawable` (penyebab gagal kompilasi CI 0.9.31).

## 0.9.31 — Launcher tidak dirender saat bermain
- Sesi game dipegang di root MainActivity (`activeGame` + callback `onStartGame` dari panel Mainkan). Selama bermain hanya `GameScreen` dan overlay sentuh yang dikomposisi; rail navigasi, kolom profil, kartu, dan background dinamis berhenti dirender sehingga lebih ringan. Saat keluar, panel Mainkan dipasang ulang dan memeriksa ulang status.
- Catatan jujur: belum dikompilasi/diuji di perangkat; perubahan hanya lolos cek statis.

## 0.9.30 — Game fullscreen & editor kontrol layar penuh
- **Saat bermain fullscreen**: layar game dibuka dalam Dialog layar penuh yang menutupi seluruh layar (termasuk rail & judul launcher), menyembunyikan status/nav bar (swipe untuk memunculkan sementara), layar tetap menyala, mendukung layar ber-cutout, dan tombol Back tidak menutup activity.
- **Editor kontrol layar penuh**: tombol “⛶ Atur Kontrol di Layar Penuh” di tab Kontrol/Setting membuka editor satu layar penuh dengan kisi bantu; tombol digeser 1:1 mengikuti jari, tombol terakhir yang digeser tersorot dan ukurannya diatur lewat slider 40–150dp, ada Reset Posisi dan Selesai. Pratinjau kecil di panel tetap tersedia.
- Catatan jujur: belum dikompilasi/diuji di perangkat; perubahan hanya lolos cek statis.

## 0.9.29 — Fix peluncuran (kelas utama/JVM terpakai) & Music Player YouTube Music
- **Fix "kelas utama tidak ditemukan di classpath"**: `invokeMain` di `axel_bridge.cpp` kini mencari kelas utama lewat `ClassLoader.getSystemClassLoader().loadClass`, dengan fallback `URLClassLoader` dari `AXEL_CLASSPATH` + set context class loader dan log diagnostik classpath. `client.jar` divalidasi benar-benar berisi kelas utama dari `version.json`; bila tidak, dianggap belum lengkap dan diunduh ulang oleh `ensureMojangFiles`.
- **Sesi JVM terpakai**: `nativeIsJvmUsed`/`NativeBridge.isJvmUsed` dipakai `RuntimeStatus.jvmUsed`; `playable` false dan panel Mainkan menampilkan instruksi force stop alih-alih membuka game yang pasti gagal. Warning palsu library ber-classifier (`natives-linux`) dihapus dari classpath.
- **Music Player wajib YouTube Music**: pencarian lagu di music.youtube.com + resolve stream audio via NewPipeExtractor v0.27.1 (JitPack, butuh core library desugaring 2.1.5), diputar ExoPlayer dengan header YouTube Music. UI baru: kotak cari, daftar hasil, playlist `videoId` tersimpan. Pemilih file lokal dihapus; track lama tanpa `videoId` dibuang.
- Catatan jujur: integrasi YouTube Music tidak resmi (berisiko melanggar ToS, bisa berhenti bila server YouTube berubah; lagu Premium/login/usia/wilayah tidak bisa diputar) dan seluruh perubahan 0.9.29 baru lolos cek statis — belum dikompilasi/diuji di perangkat.
