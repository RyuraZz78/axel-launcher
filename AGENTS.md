# Konteks Proyek — Axel Launcher

Dokumen ini adalah konteks utama proyek untuk siapa pun (manusia atau agen) yang
melanjutkan pengembangan di folder lokal `Documents/AxelLauncher`. Baca ini dulu
sebelum mengubah kode. **Perbarui dokumen ini setiap ada perubahan arsitektur,
versi, atau keputusan teknis penting.**

## 1. Tujuan & Status

- **Axel Launcher**: launcher Minecraft Java Edition untuk Android, UI landscape,
  Kotlin + Jetpack Compose. Gaya PojavLauncher, tanpa root, semua perubahan bisa
  dibalik (tidak mengubah file sistem).
- **Target pengguna**: HP Android 10+ (minSdk 26, targetSdk 28, compileSdk 35).
- **Versi saat ini**: `0.9.73` (versionCode 84) — lihat `app/build.gradle.kts`.
- **Penyimpanan**: file Minecraft + instance disimpan di `Android/data`
  (`getExternalFilesDir(null)`), fallback `filesDir`; runtime JRE/.so tetap di
  `filesDir/runtime` (alasan dlopen). Migrasi sekali jalan dari `filesDir` lama
  (marker `.migrated-from-internal-v1`). Unduhan berjalan di foreground service
  `MinecraftDownloadService` (channel `axel_download`, dataSync) lewat
  `InstanceDownloader` (StateFlow), jadi tetap berjalan di latar belakang.
- **Fitur utama**: Instance Manager (wizard popup), unduh Minecraft resmi dari
  Mojang (client, assets, libraries, natives), Modrinth (mod & modpack), loader
  resmi Fabric/Quilt/Forge/NeoForge/OptiFine, background dinamis + palet warna, pemutar
  musik bersumber WAJIB YouTube Music (Media3 ExoPlayer + NewPipeExtractor,
  pencarian MUSIC_SONGS + resolve stream audio, playlist tersimpan), overlay kontrol
  sentuh ala Bedrock yang bisa dikustomisasi (geser posisi + tambah/hapus
  tombol; default ESC/F3/F5/Command/joystick/klik kiri-kanan/lompat/jongkok/
  inventori; menahan tombol lalu menggeser jari ikut memutar kamera), Setting
  global (resolusi game, batas FPS, renderer), tab About, login
  akun online Microsoft (device code OAuth2 v2 + Xbox Live/XSTS + profil
  Minecraft; token `msa` dipakai saat meluncur) atau Ely.by (authserver.ely.by
  + authlib-injector otomatis), skin/avatar ikut segar setelah login, dan
  peluncuran game memakai **metode
  PojavLauncher asli** (JRE17/JRE21
  OpenJDK-Android + bridge dari APK Pojav). **Sistem AOE sudah DIHAPUS total.**
- **Status jujur**: kode v0.9.0 belum pernah dikompilasi/diuji di perangkat oleh
  agen pembuatnya (tidak ada Gradle/NDK di lingkungan agen). Kompilasi terjadi di
  GitHub Actions (`.github/workflows/build-apk.yml`, `:app:assembleDebug`), lalu
  APK debug diuji di HP. Jangan pernah mengklaim sudah teruji di device bila belum.

## 2. Cara Build & Uji

- **Lokal**: buka folder di Android Studio (JDK 17). Butuh NDK `26.3.11579264` (r26d; BUKAN `...265`, angka itu tidak ada di repo Google dan membuat sdkmanager gagal "Failed to find package")
  dan CMake `3.22.1` untuk `libaxelbridge.so`. Modul: `app` saja.
- **CI**: push ke `RyuraZz78/Axel-Launcher` (branch `main`/`master`) → GitHub
  Actions → artifact `axel-launcher-debug-apk`. Workflow memeriksa dulu bahwa
  `AxelApplication.kt` dan `MainActivity.kt` tidak tertukar (pernah terjadi).
- **Belum ada unit test** di repo (`app/src/test` belum ada).
- **Alur uji di HP**:
  1. Tab **Instance**: ketuk **+** untuk membuka wizard popup, pilih versi
     (disarankan **MC 1.20.4 atau lebih lama**), loader, lalu unduh.
  2. Setelah unduhan selesai aplikasi otomatis membuka panel Mainkan untuk
     instance itu; runtime bawaan (JRE17/JRE21 + bridge Pojav) dipasang
     otomatis. Bila perlu manual, panel Mainkan tetap menyediakan tombol
     unduh JRE / impor APK Pojav resmi.
  3. Tekan **▶ Mainkan** saat semua status ✓.
  4. Setting ada di ikon gear kanan atas: resolusi, batas FPS, renderer,
     kustomisasi kontrol, login offline, ganti background.
  5. Saat gagal: logcat tag `AxelBridge` (C++), `AxelJvm` (stdout/stderr JVM),
     `AxelPojav` (impor APK); file log `files/logs/axel-jvm.log` di folder game.

## 3. Peta Folder

```
app/src/main/cpp/axel_bridge.cpp     JNI libaxelbridge: peluncur JVM (jalur Pojav + cadangan)
app/src/main/cpp/CMakeLists.txt      definisi libaxelbridge.so
app/src/main/java/org/lwjgl/glfw/CallbackBridge.java
                                     kelas ART yang dicari libpojavexec.so (JANGAN dihapus)
app/src/main/java/com/axel/launcher/
  AxelApplication.kt, MainActivity.kt  Application + UI: sidebar Instance/Music/Kontrol,
                                     About di bawah, Setting ikon gear kanan atas
  core/memory/MemoryGuard.kt         validasi alokasi RAM vs perangkat (RamPreset)
  core/perf/PotatoMode.kt            mode hemat untuk HP lemah
  core/theme/*                       AxelTheme, BackgroundPalette, DynamicColorExtractor
  feature/about/AboutPanel.kt        tab About (pengganti Dashboard)
  feature/settings/GameSettings.kt   LaunchSettings: resolusi, batas FPS, renderer
  feature/account/MicrosoftAuth.kt   login Microsoft device code OAuth2 v2
                                     (login.microsoftonline.com/consumers), Xbox Live/XSTS,
                                     /launcher/login + fallback login_with_xbox, profil
                                     (+ skinUrl), refresh, MicrosoftAccountStore
                                     (prefs axel_ms_account)
  feature/account/ElyByAuth.kt       login Ely.by (authserver.ely.by, dukung 2FA),
                                     refresh, ElyAccountStore (prefs axel_ely_account),
                                     unduh + verifikasi SHA-256 authlib-injector
  feature/account/AccountSkinLoader.kt  muat skin dari URL profil (Microsoft/Ely.by),
                                     lookup Mojang/ely.by, cache + clearCache
  feature/account/MicrosoftLoginDialog.kt  dialog akun: login Microsoft, Ely.by, offline,
                                     logout per akun
  feature/background/*               DynamicBackground, BackgroundSettings
  feature/instance/*                 InstanceModels, InstanceRepository (JSON per instance),
                                     InstanceViewModel, InstanceDownloader (unduh latar
                                     belakang, StateFlow), MinecraftDownloadService
                                     (foreground service + notifikasi progres)
  feature/minecraft/*                MojangClient (API resmi Mojang, streaming, SHA-1),
                                     (dihapus 0.9.5 — kini wizard instance)
  feature/modrinth/*                 ModrinthClient (API v2: search, project, versions,
                                     resolveModInstall = mod + dependensi wajib),
                                     ModBrowserPanel (tab sidebar Mod: cari, pilih
                                     instance, unduh mod + dependensi, bisa di-scroll)
  feature/music/*                    YtMusicRepository (NewPipeExtractor: cari YT Music +
                                     resolve stream audio), MusicPlayerController (ExoPlayer,
                                     playlist YT Music tersimpan)
  feature/touchcontrol/*             ControlPanel (kustomisasi geser/tambah tombol), ControlPrefs
                                     (prefs axel_touch), OverlayConfig, TouchOverlay
  feature/launch/                    LaunchProfile (heap via MemoryGuard), RuntimeManager
                                     (status + buildLaunchSpec), GameLaunchPanel (panel
                                     Mainkan di tab Instance), GameScreen (SurfaceView)
  feature/launch/runtime/PojavRuntimeInstaller.kt
                                     unduh/ekstrak JRE17, impor APK Pojav, impor zip/tar.xz,
                                     TarReader streaming
  feature/launch/nativebridge/NativeBridge.kt
                                     wrapper JNI satu-satunya titik kontak Kotlin ↔ C++
app/proguard-rules.pro               keep rule JNI (NativeBridge, CallbackBridge, model)
.github/workflows/build-apk.yml      CI build debug APK
README.md                            ringkasan arsitektur & catatan jujur
PANDUAN-PUSH.md                      panduan unggah ke GitHub
```

## 4. Arsitektur Peluncuran (v0.9.24, mesin Axel + bridge Pojav)

Lokasi data runtime: `filesDir/runtime/` (`jre8/`, `jre17/`, `jre21/`, `lwjgl-bridge/`,
`lwjgl-bridge/jars/`). File game: `filesDir/...` sesuai `MojangClient`/panel.

1. **JRE17 OpenJDK-Android** (`PojavRuntimeInstaller.downloadAndInstallJre`):
   unduh `.tar.xz` resmi per-ABI (arm64/x86_64/arm/x86), ekstrak streaming
   dengan `TarReader` + `XZInputStream` ke `runtime/jre17/` (flatten satu folder
   pembungkus). `libjvm.so` ada di `jre17/lib/server/`.
   - **JRE8 Android** (wajib untuk MC ≤ 1.16.5 seperti 1.12): untuk arm64-v8a
     arsipnya DIBUNDEL offline di `assets/pojav-runtime/jre8/arm64.tar.xz`
     (AngelAuraMC `download_jre8`, Java 8u482) dan diekstrak
     `installBundledRuntime` ke `runtime/jre8/` (`lib/aarch64/server/libjvm.so`,
     marker `.bundled-pojav-v3`). ABI lain tetap memakai
     `PojavRuntimeInstaller.downloadAndInstallJre8` (streaming per-ABI dari
     rilis `AngelAuraMC/angelauramc-openjdk-build`,
     `download_jre8/jre8-android-{arm64,arm,x86_64,x86}.tar.xz`; rilis
     `jre8-40df388` repo Pojav lama ternyata berisi library iOS/macOS `.dylib`).
2. **Impor APK Pojav** (`importPojavApk`): salin APK ke cache, pindai 2 kali
   dengan `java.util.zip.ZipFile`:
   - `lib/<abi>/*.so` (ABI perangkat diprioritaskan) → `runtime/lwjgl-bridge/` datar
     (termasuk `libpojavexec.so`, `libgl4es_114.so`, `liblwjgl*.so`, `libopenal.so`,
     `libfreetype.so`, `libjnidispatch.so`).
   - `assets/**/lwjgl-glfw-classes.jar` → `runtime/lwjgl-bridge/jars/` (LWJGL fork
     sisi JRE: `org.lwjgl.glfw.GLFW` versi Pojav).
   Jangan menolak APK hanya karena jar tidak ada (ekstrak .so tetap jalan; status
   bridge akan ✗ secara jujur). Lindungi path traversal.
3. **`RuntimeManager.status()`**: memeriksa file Mojang + JRE + bridge Pojav
   (`isPojavBridgeInstalled` = `libpojavexec.so` + `libgl4es_114.so` +
   `lwjgl-glfw-classes.jar` tidak kosong) + memanggil `NativeBridge.ensureLoaded()`.
   `clientJarOk` memvalidasi isi `client.jar` benar-benar punya kelas utama dari
   `version.json` (`jarContainsClass`, ZipFile), bukan sekadar > 0 byte;
   `jvmUsed` = `NativeBridge.isJvmUsed()` (`nativeIsJvmUsed` di C++, true bila
   `g_vmCreated`/`g_pojav.vmStarted`); `playable` false saat `jvmUsed` dan UI panel
   Mainkan menampilkan instruksi force stop. `requiredJava` diambil dari
   `version.json` `javaVersion.majorVersion` (tanpa field = 8 untuk json lama);
   JVM dianggap ada hanya bila JRE yang sesuai terpasang (≤8 → JRE8, ≥21 → JRE21,
   lainnya JRE17/JRE21).
4. **`RuntimeManager.buildLaunchSpec()`**: menyusun dari `version.json` resmi:
   - classpath: `lwjgl-glfw-classes.jar` **paling depan**, jar lain di
     `lwjgl-bridge/**`, client.jar (hanya bila berisi kelas utama, kalau tidak
     warning minta unduh ulang), library Maven Mojang yang lolos rule linux
     dan ada di disk. Entri ber-classifier `group:artifact:version:natives-linux`
     dilewati (natives, bukan classpath; tidak memunculkan warning palsu).
     Library `org.lwjgl*` Mojang dilewati karena Pojav sudah membawa LWJGL fork +
     lapisan kompatibilitas LWJGL2 (lwjglx) di `lwjgl-glfw-classes.jar`.
   - argumen JVM: opsi instance dari `profile.jvmArgs` (hanya yang diawali `-`, bukan
     `--`; opsi yang ditimpa dibuang) + opsi wajib Pojav (`-Djava.home`,
     `-Duser.home`, `-Dos.name=Linux`, `-Dos.version=Android-<REL>`,
     `-Dorg.lwjgl.opengl.libname=libgl4es_114.so`, `-Dorg.lwjgl.freetype.libname=…`,
     `-Dglfwstub.windowWidth/Height/initEgl=false`, `-Djna.boot.library.path`,
     `-Dlog4j2.formatMsgNoLookups=true`, `-XX:ActiveProcessorCount`, dst).
   - argumen game: versi lama (≤1.12) memakai `minecraftArguments` dari version.json
     dengan placeholder `${...}` yang diganti per-token; versi modern memakai
     `--username --version --gameDir --assetsDir --assetIndex --uuid
     --accessToken --userType --versionType release`. Parameter opsional `accessToken`/
     `uuid`/`userType` (default offline: uuid nol, `0`, `legacy`); akun Microsoft
     memakai token MC asli, UUID profil, dan `msa`.
   - env `AXEL_*` (kontrak dengan C++): `AXEL_RUNTIME_ROOT`, `AXEL_JVM_HOME`,
     `AXEL_LIB_DIR`, `AXEL_CLASSPATH`, `AXEL_MAIN_CLASS`, `AXEL_GAME_ARGS`
     (baris dipisah `\n`), `AXEL_GAME_DIR`, `AXEL_WINDOW_WIDTH/HEIGHT`,
     `AXEL_ENGINE=pojav` (default v0.9.37: jalur utama VMLauncher Pojav/JLI_Launch;
     "axel" = mesin Axel JNI_CreateJavaVM opsional, gagal menemukan kelas utama di perangkat).
   - env proses Pojav: `JAVA_HOME`, `HOME`, `TMPDIR`, `LD_LIBRARY_PATH`,
     `LIBGL_MIPMAP/NOERROR/NOINTOVLHACK/NORMALIZE`, `LIBGL_ES` (2 untuk
     opengles2, selain itu 3), `FORCE_VSYNC=false`, `POJAV_RENDERER` dari Setting
     (opengles3 default / opengles2 / vulkan eksperimental), `AWTSTUB_WIDTH/HEIGHT`,
     `POJAV_NATIVEDIR`.
   Jangan hapus `FORCE_VSYNC`/`POJAV_RENDERER` (kode Pojav membaca keduanya).
5. **C++ `axel_bridge.cpp`** (`libaxelbridge.so`):
   - `nativeStartGame` (thread ART): `ensurePojavRegistered()` → `dlopen
     libpojavexec.so` (RTLD_NOW|RTLD_GLOBAL) → panggil `JNI_OnLoad(vm ART)` →
     `dlsym` `VMLauncher_launchJVM`, `JREUtils_setupBridgeWindow/releaseBridgeWindow/
     setLdLibraryPath`, `critical_send_*` → simpan `winW/winH` dari `AXEL_WINDOW_*`.
     Kelas `org.lwjgl.glfw.CallbackBridge` (di Java app) wajib ada dan tidak boleh
     di-obfuscate. `FindClass` harus berjalan di thread Java pemanggil.
   - **MESIN AXEL (opt-in `AXEL_ENGINE=axel`)** `runAxelLaunch`: thread game attach ART, `applyEnv`
     (semua env non-`AXEL_`), `LD_LIBRARY_PATH` = folder libjvm + `<jre>/lib` +
     lwjgl-bridge + env Kotlin, `setLdLibraryPath`, lalu `loadMinimalJreLibs`
     (hanya libjli/libjava/libverify + libjvm; BUKAN semua .so),
     `setupBridgeWindow(surface)`, `chdir(gameDir)`, susun opsi
     `JNI_CreateJavaVM` dari jvmArgs instance/Kotlin + `-Djava.class.path`
     (classpath dari `AXEL_CLASSPATH`; `-cp`/dup java.class.path dibuang; jamin
     java.home/java.library.path/os.name), `JNI_CreateJavaVM(ignoreUnrecognized)`,
     lalu resolusi `mainClass` lewat `ClassLoader.getSystemClassLoader().loadClass`
     (fallback `URLClassLoader(AXEL_CLASSPATH)` + set context class loader, log
     diagnostik classpath) + `main(String[])` lewat JNI (`invokeMain`).
     Tanpa lapisan VMLauncher/JLI_Launch. Sukses → `SELESAI: ... (mesin Axel)`.
     Gagal membuat JVM → fallback otomatis ke VMLauncher Pojav (di bawah).
   - **JALUR UTAMA POJAV** `runPojavLaunch`/`launchViaPojav` (default
     `AXEL_ENGINE=pojav`; juga cadangan otomatis bila `JNI_CreateJavaVM` gagal):
     thread game attach ART, `applyEnv`, `LD_LIBRARY_PATH` + `setLdLibraryPath`,
     preload GLOBAL renderer (`libgl4es_114.so`; `vulkan` → `libOSMesa.so`),
     muat semua .so JRE (`loadJreNativeLibs`), preload `libopenal.so`, pasang
     exit hook (`libbytehook.so` + `libexithook.so` → `JREUtils_initializeHooks`),
     kirim ukuran jendela awal (`critical_send_screen_size(winW, winH)`),
     `setupBridgeWindow(surface)`, `chdir(gameDir)`, argv `["java", jvmArgs...,
     "-cp", classpath, mainClass, gameArgs...]` → `VMLauncher.launchJVM`
     (`JLI_Launch`). `rc != 0` → `GAGAL: JVM Minecraft berhenti dengan kode N`.
     Stdout/stderr JVM dialihkan sekali ke logcat `AxelJvm` + file
     `logs/axel-jvm.log` (`redirectJvmOutput`, thread `jvmLogThread`).
     Setelah JVM berhenti: `releaseBridgeWindow` + GlobalRef surface dilepas.
   - JANGAN hapus jalur cadangan VMLauncher: itu jaring pengaman bila
     `JNI_CreateJavaVM` bermasalah di perangkat tertentu.
   - **Exit trap + exit hook Pojav (WAJIB, v0.9.41)**: `ensurePojavRegistered`
     mencari `JREUtils_setupExitMethod` lalu memanggilnya dengan
     `net.kdt.pojavlaunch.ExitActivity.getAppContext()` (stub
     `app/src/main/java/net/kdt/pojavlaunch/ExitActivity.java`, di-init di
     `AxelApplication.onCreate`, dijaga ProGuard). Tanpa ini `nominal_exit`
     (dipanggil `launchJVM` saat SIGABRT/exit) me-dereference `exitTrap_jvm`
     NULL → SIGSEGV/force close. `installExitHooks` memuat `libbytehook.so`
     lalu `libexithook.so` (RTLD_GLOBAL) dan memanggil
     `Java_net_kdt_pojavlaunch_utils_JREUtils_initializeHooks`. Saat JVM
     berhenti dengan kode != 0, `ExitActivity.showExitMessage(Context,IZ)V`
     mencatat ke logcat `AxelExit` + `<filesDir>/logs/axel-exit.txt` lalu
     proses ditutup lewat `System.exit(0)` (perilaku Pojav: game selesai =
     aplikasi ikut tertutup; tidak kembali ke launcher).
   - input `nativeSendInput(eventType, a, b, c)`: 1=KEY_DOWN, 2=KEY_UP (keycode
     GLFW, a; `sendChar` untuk 32..126 saat down), 3=TOUCH_MOVE (a,b 0..1 →
     piksel jendela), 4=TOUCH_DOWN (kursor + mouse kiri tekan), 5=TOUCH_UP,
     6=SCROLL (a=xoffset, b=yoffset). `sendScreenSize(winW, winH)` dikirim sekali
     sebelum event pertama. Semua lewat `critical_send_*` bila tersedia.
   - `nativeStatus()`: "Siap." / "MEMULAI:" / "MENYIAPKAN:" / "MEMUAT_JVM:" /
     "MEMBUAT_JVM:" / "MENJALANKAN:" / "SELESAI:" / "GAGAL:" / "BELUM_TERSEDIA:" /
     "SEDANG_BERJALAN:".
   - **JVM hanya bisa dijalankan sekali per proses**: percobaan kedua mengembalikan
     GAGAL "sudah pernah dijalankan… force stop". Ini disengaja.
   - **JANGAN hapus pemanggilan `setupExitMethod`/`initializeHooks`** dan kelas
     stub `net.kdt.pojavlaunch.ExitActivity`: keduanya syarat agar exit/abort JVM
     ditangani `nominal_exit` dengan aman, bukan SIGSEGV.
   - Saat JRE memuat `libpojavexec.so` lewat `System.loadLibrary("pojavexec")`,
     `JNI_OnLoad` dipanggil lagi dengan vm JRE (cabang yang mengisi `runtimeJavaVMPtr`);
     ini normal dan diandalkan GLFW Pojav.
6. **Kotlin `NativeBridge`**: `ensureLoaded()`, `startGame(surface, args, env)`,
   `status()`, `isJvmUsed()`, `sendInput(eventType, a, b, c)`; konstanta di `InputEvent`.
   Nama simbol JNI harus cocok dengan `Java_com_axel_launcher_feature_launch_nativebridge_NativeBridge_*`
   di C++ (`nativeStartGame`, `nativeStatus`, `nativeIsJvmUsed`, `nativeSendInput`).
7. **`GameScreen`**: `SurfaceView` + `TouchOverlay`. Deteksi menu vs
   in-game memakai status grab kursor GLFW: `CallbackBridge.onGrabStateChanged(Z)`
   (dipanggil libpojavexec dari `nativeSetGrabbing`) menyimpan
   `CallbackBridge.cursorGrabbed` (getter `isCursorGrabbed()`); true = kursor
   di-grab = in-game, false = menu/GUI. Mode menu: sentuhan langsung = kursor
   ke titik sentuh + TOUCH_DOWN (klik kiri), geser = TOUCH_MOVE menarik kursor
   dengan tombol kiri tertahan (slider/tombol GUI terjangkau), lepas =
   TOUCH_UP. Mode in-game: geser jari hanya memutar kamera (delta relatif *
   sensitivitas 1.4 * 1080/tinggi layar lewat TOUCH_MOVE), ketukan TIDAK
   pernah mengklik. Tidak ada tombol overlay ATTACK/INTERACT (dihapus dari enum
   `OverlayFeature`, layout default, dan migrasi `ControlPrefs` versi 5).
   Jumlah jari berubah/terangkat = lacak ulang tanpa lompatan (jari yang
   menahan tombol tidak mengganggu drag kamera). Menahan tombol overlay biasa
   lalu menggeser jari melewati touch slop ikut memutar kamera lewat callback
   `onCameraDrag` sambil tombol tetap ditekan; `rotateCamera` memakai kursor
   GLFW bersama. Status bar & navigation bar disembunyikan otomatis (immersive
   sticky) di dialog GameScreen dan di MainActivity, lalu disembunyikan ulang
   lewat listener fokus window + insets bila muncul lagi. Bar status/Exit di
   atas layar DIHAPUS; saat status FINISHED GameScreen otomatis memanggil
   onExit (kembali ke launcher); Back saat JVM berjalan membuka konfirmasi
   keluar paksa. Tombol musik dalam game bisa digeser (posisi fraksi layar
   disimpan di prefs axel_touch key musicPillX/musicPillY).
   Tombol overlay → keycode GLFW: JUMP 32 (Space), SNEAK 340 (Left Shift),
   SPRINT 341 (Left Ctrl), INVENTORY 69 (E), HOTBAR 49 (1), CHAT 84 (T),
   DROP 81 (Q), PAUSE 256 (Esc), PERSPECTIVE 294 (F5), DEBUG 292 (F3),
   COMMAND 47 (/). Kontrol default: PAUSE, DEBUG, PERSPECTIVE, COMMAND,
   JOYSTICK, JUMP, SNEAK, INVENTORY (plus SPRINT/DPAD/CAMERA_GESTURE/CHAT/DROP
   opsional); joystick tidak berubah warna/ukuran saat dipakai. Status bridge
   dipoll tiap 500 ms; kegagalan ditampilkan jujur di kartu.

## 5. Aturan & Konvensi (WAJIB)

- **Jangan hapus fitur yang ada** dan jangan ganti implementasi nyata dengan
  placeholder/dummy. Jangan menghapus panggilan `NativeBridge` atau mengganti
  sistem peluncuran dengan tiruan. (Pengecualian: sistem AOE `core/optimal/*`
  dan tab Dashboard memang sudah dihapus atas permintaan pengguna di 0.9.24 -
  jangan dihidupkan lagi.)
- Pertahankan paket & arsitektur yang ada (`com.axel.launcher.feature.*`,
  `core.*`). Cek hubungan API antar-file sebelum mengubah tanda tangan.
- UI update hanya lewat ViewModel + `StateFlow`; jangan simpan `Context`/`Activity`
  di singleton; Context hanya `applicationContext` di repository/installer.
- Semua unduhan/ekstraksi besar wajib streaming (`BufferedInputStream`, buffer
  64 KB, `FileOutputStream`), tidak pernah `readBytes()` untuk file besar.
- Singletons hanya `object` tanpa Context (mis. `NativeBridge`, `PotatoMode`).
- Android 10+ tanpa root; `targetSdk = 28` **disengaja** agar `dlopen` kode native
  dari `filesDir` (JRE/bridge) diizinkan — jangan naikkan tanpa solusi lain.
- `ProGuard`: pertahankan `-keep` untuk `NativeBridge`, `org.lwjgl.glfw.CallbackBridge`,
  model serialisasi.
- **Komentar blok Kotlin bersarang**: jangan pernah menulis urutan `/*` di dalam
  KDoc/komentar blok (mis. glob `*.so` setelah garis miring).
- Teks UI dan pesan error dalam **bahasa Indonesia**, jujur apa adanya
  ("BELUM_TERSEDIA", "GAGAL", daftar kekurangan).
- JANGAN pakai `android.view.Surface` di tipe publik kecuali di parameter `Any?`
  pada `NativeBridge` (agar tidak bocor).
- Jangan mengklaim sudah dikompilasi/diuji bila belum; jika hanya cek statis,
  katakan begitu.
- Setelah mengubah kode: perbarui versi di `app/build.gradle.kts`
  (versionCode +1, versionName), perbarui `README.md`/`AGENTS.md` bila relevan,
  dan lakukan cek statis (keseimbangan kurung, grep pemanggil & simbol JNI).

## 6. Batasan & Hal yang Belum Selesai

- Runtime bawaan APK berisi JRE8 + JRE17 + JRE21 + bridge (arm64-v8a), semuanya
  offline; ABI lain mengunduh JRE dari GitHub/AngelAuraMC. JRE8 untuk MC ≤1.16.5
  (mis. 1.12) berasal dari rilis AngelAuraMC (rilis JRE8 repo Pojav lama berisi
  `.dylib` iOS/macOS, bukan `.so` Android).
- Renderer: **OpenGL ES 3 via GL4ES** (`opengles3`) default, `opengles2`
  tersedia. Opsi Vulkan/Zink di Setting bersifat eksperimental dan belum ada
  library Zink yang dibundel.
- Pemutar musik WAJIB dari YouTube Music: pencarian `YtMusicRepository.search`
  (NewPipeExtractor v0.27.1 lewat JitPack, filter `MUSIC_SONGS`) + `resolveAudio`
  (`StreamInfo.getInfo(ServiceList.YouTube, watch?v=ID)`, pilih M4A progressive
  lalu WebM/Opus) diputar ExoPlayer dengan header Origin/Referer YouTube Music.
  Playlist + volume di prefs `axel_music`; `MusicTrack` berbasis `videoId`
  (track lama tanpa videoId dibuang saat load). Wajib core library desugaring
  (NewPipeExtractor memakai API Java 11+). Integrasi TIDAK RESMI, butuh internet,
  berisiko melanggar ToS YouTube dan bisa berhenti bila server berubah; belum
  diuji end-to-end di perangkat.
- Batas FPS ditulis ke options.txt instance (`maxFps`, 260 = tak terbatas)
  lewat `GameSettings.applyFpsLimit` saat game dimulai; resolusi & renderer
  diambil dari `LaunchSettings` (prefs `axel_settings`). Sejak v0.9.65
  resolusi diatur sebagai **persentase 40..100** (`LaunchSettings.resolutionPercent`,
  key prefs `resolutionPercent`, default 100; key lama `windowWidth`/`windowHeight`
  dibuang saat simpan) lewat Slider kiri-kanan di tab Setting (preset & input
  tinggi manual dihapus). `GameSettings.fullscreenResolution(context, percent)`
  menghitung lebar & tinggi lanskap dengan mengalikan ukuran layar fisik penuh
  (`WindowManager.maximumWindowMetrics` API 30+ / `Display.getRealSize` API <30,
  fallback `displayMetrics`) dengan persen yang sama, dibulatkan genap, tanpa
  batas minimum berbeda per sisi (hanya cap proporsional 3840×2160) sehingga
  rasio aspek selalu sama dengan layar dan gambar tidak gepeng. Nilai ini
  dipakai untuk options.txt (`overrideWidth/Height`), argumen JVM
  `glfwstub.windowWidth/Height`, env `AXEL_WINDOW_WIDTH/HEIGHT`, dan
  `SurfaceView.setFixedSize` (surface tetap fullscreen, hanya buffer render
  yang diperkecil). Resolusi hanya diatur di tab Setting.
- Overlay kontrol sentuh (`TouchOverlay`) **hanya ditampilkan saat in-game**:
  `GameScreen` mem-poll `CallbackBridge.isCursorGrabbed()` tiap 200 ms; di
  menu/GUI overlay tidak dikomposisi sama sekali sehingga tombol GUI Minecraft
  bebas disentuh, dan semua key yang masih tertahan dilepas (KEY_UP) saat
  keluar dari in-game. Zona transparan ketuk-hotbar (bawah-tengah, 9 kolom)
  juga hanya aktif saat **in-game** (`hotbarTapEnabled = inGame`).
- AOE dihapus: tidak ada lagi `core/optimal`, `feature/dashboard`, tombol
  "Optimalkan", thermal/performance monitor, atau log `aoe-optimization.log`.
- Login Microsoft online (v0.9.64, `MicrosoftAuth.kt`) memakai device code
  OAuth2 v2: `https://login.microsoftonline.com/consumers/oauth2/v2.0/devicecode`
  + `/token`, client ID publik `c36a9fb6-4f2a-41ff-90bd-ae7cc92031eb`, scope
  `XboxLive.SignIn XboxLive.offline_access` (menggantikan alur MBI_SSL lama yang
  gagal). Xbox Live `RpsTicket` coba `d=` lalu `t=` dengan header
  `x-xbl-contract-version: 1`; XSTS dengan header sama (XErr
  2148916233/2148916238/2148916235/2148916227 diterjemahkan); login MC coba
  `/launcher/login` (`xtoken` `XBL3.0 x=<uhs>;<xsts>`, `platform=PC_LAUNCHER`)
  lalu fallback `/authentication/login_with_xbox`; profil `GET /minecraft/profile`
  (404 = tidak punya MC Java) menyimpan `skinUrl` dari `skins[0].url`.
  Token di prefs `axel_ms_account`; `GameLaunchPanel` me-refresh token
  kedaluwarsa sebelum meluncur dan meneruskan `accessToken`/`uuid`/`userType=msa`.
  BELUM diuji end-to-end di perangkat — endpoint bisa berubah bila Microsoft
  mengubah layanan.
- Login Ely.by (v0.9.64, `ElyByAuth.kt`): `POST https://authserver.ely.by/auth/authenticate`
  JSON `{username,password,clientToken,requestUser:true}`; bila 401 "Account
  protected with two factor auth." dialog meminta kode TOTP dan mengirim
  `password:token`; `/auth/refresh` untuk token; password TIDAK pernah
  disimpan, hanya token di prefs `axel_ely_account`. Saat meluncur,
  `ElyByAuth.ensureAuthlibInjector` mengunduh `authlib-injector` resmi
  (latest.json, streaming 64 KB, verifikasi SHA-256) ke
  `filesDir/runtime/authlib-injector/authlib-injector.jar` dan
  `RuntimeManager.buildLaunchSpec` menambah `-javaagent:<jar>=ely.by`;
  kredensial memakai `userType=mojang`. Hanya satu akun online aktif
  (Microsoft ATAU Ely.by); login/offline lain mengosongkan akun sebelumnya.
  BELUM diuji end-to-end dengan akun asli di perangkat.
- Skin/avatar (v0.9.64, `AccountSkinLoader.kt`): `load(context, playerName,
  skinUrl, preferElyBy, forceRefresh)` memakai URL skin dari profil Microsoft
  atau `https://skinsystem.ely.by/skins/<nama>.png` (fallback
  `/textures/<nama>`), lalu lookup Mojang untuk offline; cache per nama+hash URL,
  `clearCache` dipanggil saat login/ganti akun/offline. `MainActivity`
  meneruskan `skinUrl`/`preferElyBy`/`accountKey` ke `PlayerSkin` sehingga
  avatar ikut berganti begitu login.
- Tombol "Import .zip" di tab Instance DIHAPUS di v0.9.64 (UI impor instance
  dibuang); metode `InstanceRepository.importInstance` masih ada di kode untuk
  kompatibilitas.
- `dummyMemory()` di `GameLaunchPanel` hanya fallback pratinjau bila
  `deviceMemory` tidak diberikan.
- `lib/arm64-v8a` dll. TIDAK dibundel di APK Axel; JRE dan bridge diimpor saat
  runtime dari sumber resmi (lihat bagian 4).
- `importRuntimeZip`/`importLwjglZip` (jalur zip lama) masih ada untuk
  kompatibilitas; bridge dianggap siap hanya lewat `isPojavBridgeInstalled()`.

## 7. Langkah Berikutnya (ide, belum dikerjakan)

1. Verifikasi build CI v0.9.0 dan uji di HP; kumpulkan logcat `AxelBridge`/
   `AxelJvm` bila gagal, perbaiki argumen/env atau urutan inisialisasi.
2. Tangani restart setelah game ditutup tanpa force stop (mis. minta pengguna
   menutup aplikasi atau menampilkan instruksi jelas — saat ini kartu GAGAL
   sudah menyarankan force stop).
3. Dukungan JRE21 (unduh runtime kedua) untuk MC 1.20.5+ dan pemilihan otomatis
   berdasarkan `javaVersion.majorVersion`.
4. Dukungan mod loader (Forge/Fabric/Quilt) di `buildLaunchSpec` & unduhan.
5. Uji end-to-end login Microsoft di HP (device code, Xbox Live/XSTS, token
   `msa` diterima server saat join), lalu perbaiki bila ada pesan error Microsoft.
6. Uji unit untuk `RuntimeManager` (rule linux, penyusunan argumen) dan
   `PojavRuntimeInstaller` (nama entry, pemilihan ABI).

## 8. Riwayat Singkat Versi

- 0.3.0–0.8.2: UI landscape, tema kontras, 7 tab, unduhan Mojang resmi, JRE17
  Pojav, impor LWJGL zip, `RuntimeManager`, NativeBridge, GameScreen.
- 0.9.0: jalur Pojav asli — impor APK PojavLauncher resmi (`importPojavApk`),
  kelas ART `org.lwjgl.glfw.CallbackBridge`, `axel_bridge.cpp` ditulis ulang
  (JNI_OnLoad ART, setupBridgeWindow, VMLauncher.launchJVM, `critical_send_*`,
  log JVM ke logcat `AxelJvm` + file), argumen/env gaya Pojav di
  `buildLaunchSpec`, keycode GLFW di overlay, status JNI memuat `libaxelbridge`,
  keep rule ProGuard, versi 0.9.0/11.


- 0.9.5: Sistem multi-instance lengkap (spec MULTI-INSTANCE) — menu/tab
  "Minecraft" DIHAPUS dari sidebar (rail kini scrollable); unduhan versi Mojang
  pindah ke wizard buat instance. InstanceModels diperluas (status, Java
  runtime, resolusi, argumen JVM tambahan); InstanceRepository: subfolder
  isolasi game/{mods,config,resourcepacks,shaderpacks,saves,screenshots},
  backupInstance/exportInstance/importInstance/inspect (repair), refreshModCount.
  File baru: ModLoaderClient (Fabric meta.fabricmc.net, Quilt
  meta.quiltmc.org, Forge files.minecraftforge.net, NeoForge
  maven.neoforged.net — kompatibilitas selalu dari metadata resmi; Forge/
  NeoForge: ekstrak version.json installer, prosesor installer tidak dijalankan),
  InstanceWizard (4 langkah: versi Mojang piston-meta v2 + cari/filter
  release/snapshot/old_beta/old_alpha → loader kompatibel → nama/RAM/resolusi →
  unduh client+assets+libraries SHA-1 (resume HTTP Range, .part dipertahankan
  saat batal) + loader, profil ditulis ke loader-profile.json), ManageInstanceCard
  (Play/Manage: RAM/Java/resolusi/argumen, Duplicate/Export/Backup/Repair,
  hitungan folder, Hapus dengan backup dulu). RuntimeManager.buildLaunchSpec:
  parameter opsional LoaderProfile + extraJvmArgs — classpath loader (cek
  kecocokan versi MC), mainClass loader, argumen game loader, dan
  game/mods/*.jar aktif per instance ditambahkan. MojangClient.fetchManifest
  kini piston-meta.mojang.com; downloadVerified/downloadClient mendukung resume
  Range (206; .part tidak dihapus saat cancel di downloadClient). MinecraftDownloadPanel.kt
  DIHAPUS (digantikan wizard). Download Mojang lama yang sudah terpasang tetap
  dipakai dari cache minecraftRoot bersama. SEPENUHNYA belum dikompilasi — cek
  statis saja (kurung seimbang, pemanggil & simbol JNI utuh).

- 0.9.6/17: fix compile CI — destructuring loop insertMavenLibraries ambigu, escape regex `\d`/`\s` tidak valid di string Kotlin.

- 0.9.7/18: fix compile CI lanjutan — regex forgeMinecraftVersions jadi raw string (escape `"` mengakhiri string), tambah import decodeFromString GameLaunchPanel; audit statis: string tak-tertutup 0, destructuring aneh 0.

- 0.9.8/19: fix 404 aset Mojang — URL object wajib format resources.../<2char pertama>/<hash>, sebelumnya hanya /<hash> sehingga selalu 404 (bug lama MojangClient.downloadAssets).

- 0.9.9/20: teks lebih kontras (AxelTheme: surface alpha .96/.97, onSurface/onSurfaceVariant solid, outline jelas, error kontras) + wizard buat instance jadi popup Dialog tengah layar (usePlatformDefaultWidth=false, 72% lebar, scrim). Cek keseimbangan kurung memakai stripper string/komentar yang benar (penghitung regex lama tertipu kurung di dalam string).

- 0.9.10/21: kontras UI mengikuti luminansi background — ExtractedPalette kini membawa meanLuminance+dominantLuminance (WCAG dari bitmap sampel); AxelTheme memilih sisi gelap/terang dari luminansi background (bukan tema sistem), surface di-tint dominan tapi pekat (alpha .97-.98), primary/secondary dipaksa kontras >=3.0, errorContainer/on* eksplisit di semua cabang; MainActivity: surface alpha .35-.92 dinormalkan ke .92-.98, scrim Hitam diganti surface gradien adaptif, Color.White hardcode & teks errorContainer -> onSurface/error; kartu fitur lain alpha .88-.94 -> .97-.98. Cek kurung stripper benar: semua file seimbang.

- 0.9.11/22: popup wizard instance lebih compact (lebar 72%->54%, tinggi 88%->80%, padding 16->10dp, spacer rapat, list versi max 300->190dp & loader 260->168dp, item padding 12x8->10x5dp) + teks versi Minecraft/loader dibuat tegas (selalu Bold bodyMedium onSurface, kartu terpilih memakai primaryContainer/onPrimaryContainer, info jumlah versi SemiBold onSurface) + warna dasar cabang gelap diganti hitam agak terang/abu-hitam (#0B0F14/#12181F -> #232A31/#272F38, surfaceVariant #39434F; fallback, ekstraksi, dynamic). Cek kurung stripper: seimbang.

- 0.9.12/23: struktur popup wizard instance diubah jadi form satu layar TIPE VERSI (release/snapshot/old_beta/old_alpha/semua) -> VERSION (cari + daftar pilihan, pilih langsung memuat loader kompatibel) -> LOADER (Vanilla/Fabric/Forge/NeoForge/Quilt + daftar versi kompatibel) -> MODPACK source Modrinth (ModrinthClient.searchModpacks facet project_type:modpack; CONFIRM mengunduh .mrpack kompatibel via downloadLatestModpackFile ke game/modpacks/, SHA-1 streaming, tidak diekstrak otomatis) -> nama/RAM/resolusi ringkas -> tombol CONFIRM penuh + ringkasan pilihan. Wizard kini menerima ModrinthClient (app.modrinthClient diteruskan MainActivity). Langkah unduh tetap di popup yang sama setelah CONFIRM.

- 0.9.13/24: fix compile CI 0.9.12 — `app` tidak ada di scope AxelHome, jadi ModrinthClient sekarang diteruskan sebagai parameter `modrinthClient` AxelHome (dari app.modrinthClient di pemanggil) lalu ke CreateInstanceWizard(modrinth = modrinthClient). Cek kurung MainActivity seimbang.

- 0.9.14/25: chip Background/Hapus BG di kanan atas area utama DIHAPUS (ganti background tetap ada di tab Setting: Ganti/Hapus Background); ikon sidebar emoji berwarna diganti RailIcon minimalis digambar Canvas garis 1 warna tema-aware (kubus Instance, grafik Dashboard, not Music, d-pad Kontrol, segitiga Mainkan, gear Setting; aktif = primaryContainer + garis lebih tebal) dan MainTab.icon dihapus; avatar lingkaran huruf diganti PlayerSkin: skin player bloky ala Minecraft digambar Canvas, warna kulit/rambut/baju/celana diturunkan stabil dari hash nama akun (tiap nama beda tampilan tanpa file skin eksternal).

- 0.9.15/26: PlayerSkin digambar ulang persis model pemain Minecraft 3D 1:1 — kotak kepala 8x8x8, badan 8x12x4, lengan/kaki 4x12x4 (total tinggi 32 piksel), proyeksi ortografik miring tetap (layarX=x+0.38z, layarY=y-0.22z) sehingga wajah depan + sisi kanan + atas terlihat; semua sisi digambar berurutan (sisi, atas, depan) dengan shading tetap, overlay rambut diperbesar 0.5 piksel seperti model asli, wajah Steve standar (rambut 2 baris, mata, hidung, mulut), lengan baju 5px lalu kulit, kaki celana lalu sepatu 2px. Menghapus @Composable yang salah pada data class McBox dari kode sebelumnya. Cek kurung stripper: seimbang.

- 0.9.16/27: PlayerSkin kini BISA DIGESER untuk memutar 3D — render diganti dari proyeksi miring tetap menjadi model kubus asli (kepala 8x8x8, badan 8x12x4, lengan/kaki 4x12x4) dengan rotasi yaw (geser horizontal) + pitch terbatas (geser vertikal, -0.45..0.55 rad) dan painter algorithm (semua wajah McFace diurutkan kedalaman kamera lalu digambar ulang terurut, drawPath langsung di quadFace dihapus) sehingga sisi yang menghadap kamera selalu benar; detail piksel wajah/lengan/sepatu/rambut digambar per-piksel 1x1 model pada bidang yang benar (wajah kepala z=-2 setelah kepala digeser z -2..6). Label petunjuk "geser untuk memutar" di bawah skin. Cek kurung stripper: seimbang.

- 0.9.17/28: fix compile CI 0.9.16 — tambah import detectDragGestures (androidx.compose.foundation.gestures) & pointerInput yang hilang sehingga error pointerInput/detectDragGestures/consume/x/y hilang; RailButton ditandai @Composable (memanggil RailIcon/Text). Cek kurung stripper: seimbang.

- 0.9.18/29: setelah unduh instance selesai di wizard, langsung main — AxelHome.onCreated (baru) memilih instance, meng-set autoPlayInstanceId, dan pindah ke tab Mainkan; GameLaunchPanel menerima autoPlay/onAutoPlayConsumed: showGame diinisialisasi dari autoPlay per instance dan LaunchedEffect membuka game begitu status playable terkonfirmasi (bila JRE/bridge belum ada, panel tetap di Mainkan menampilkan tombol unduh/impor yang kurang, lalu autoPlay dikonsumsi agar tidak terbuka diam-diam nanti). Cek kurung stripper: seimbang.

- 0.9.19/30: buat playable otomatis — PojavRuntimeInstaller.downloadAndInstallPojavBridge mengunduh APK PojavLauncher resmi rilis gladiolus dari GitHub (streaming+progres) lalu mengekstrak bridge (importPojavApkFile dipisah dari importPojavApk); GameLaunchPanel.autoPrepareRuntime memasang JRE17 + bridge otomatis bila file MC lengkap, autoPlay kini memicu pemasangan itu (bukan menyerah) lalu membuka GameScreen begitu playable, dan tombol ⚡ Pasang Otomatis & Mainkan tersedia manual. Cek kurung stripper: seimbang.

- 0.9.20/31: runtime Pojav DIBUNDEL di APK — assets/pojav-runtime/ berisi hasil ekstrak PojavLauncher.apk resmi gladiolus milik pengguna: lib/arm64-v8a/*.so (libpojavexec, libgl4es_114, LWJGL, OpenAL, freetype, OSMesa, dll; 21 file), jars/lwjgl-glfw-classes.jar, jre21/universal.tar.xz + bin-arm64.tar.xz. PojavRuntimeInstaller.installBundledRuntime(context) menyalin bridge + mengekstrak JRE21 ke runtime/ sekali (marker .bundled-pojav-v1), isJre21Installed() memeriksa lib/<arch>/server/libjvm.so; RuntimeManager memilih JVM sesuai javaVersion vs requiredJava (JRE21 untuk MC ≥1.20.5, JRE17 untuk lainnya) + LD_LIBRARY_PATH/java.library.path ikut lib/<arch>; axel_bridge.cpp: listSubDirs + loadJreNativeLibs memuat lib/<arch>/{,jli,server}, kandidat libjvm.so mencakup lib/aarch64|arm|amd64/server, jvmDir dari parent jvmLib; GameLaunchPanel.autoPrepareRuntime mencoba runtime bawaan dulu (offline) baru unduh GitHub bila kurang. Runtime bawaan hanya arm64-v8a; ABI lain jatuh ke unduhan APK penuh. Cek kurung stripper: seimbang.

- 0.9.21/32: bundel JRE17 juga — assets/pojav-runtime/jre17/ (universal.tar.xz + bin-arm64.tar.xz dari components/jre-new Pojav, Java 17.0.14). installBundledRuntime kini mengekstrak JRE17 ke runtime/jre17 DAN JRE21 ke runtime/jre21 (marker .bundled-pojav-v2), plus helper isJre17Installed; RuntimeManager memilih JRE17 untuk MC yang butuh ≤17 dan JRE21 untuk ≥21. Cek kurung stripper: seimbang.

- 0.9.22/33: fix compile CI 0.9.21 — jre17Dir (tidak ada) diganti jreDir pada ekstraksi JRE17 bawaan.

- 0.9.45/56: Manage instance dirapikan + hapus benar-benar menghapus Minecraft — `InstanceRepository.delete` kini menghapus TOTAL folder instance (metadata, game/ termasuk mods/saves/config/resourcepacks/shaderpacks/screenshots/modpacks, loaderlibs, backups, exports, loader-profile.json), memvalidasi path canonical di bawah instances/, mengembalikan byte dibebaskan, dan melempar error bila masih ada sisa (tidak lagi backup otomatis di dalam folder yang langsung dihapus); tambah `instanceSizeBytes`, `otherInstancesUsing`, `sharedMinecraftSizeBytes`, `deleteSharedMinecraft` (hapus `<minecraftRoot>/<versi>/` client.jar/json/natives bila tidak ada instance lain memakai versi itu, + assets/libraries bila tidak ada instance lain sama sekali); `InstanceRepository` menerima `minecraftRoot` (diteruskan `AxelApplication`). `ManageInstanceCard` ditata ulang: header nama + pil status, pil RAM/Mod/Data, tombol PLAY/Manage, seksi berkartu (Konfigurasi Peluncuran, Data & Arsip dengan jumlah item folder + Duplicate/Backup/Export/Repair, Zona Berbahaya), dialog hapus menjelaskan apa yang dihapus + estimasi ukuran + checkbox backup ke `instances/_backups` (opsional, default mati) + checkbox hapus file Minecraft bersama versi itu (otomatis aktif bila tidak dipakai instance lain, nonaktif dengan alasan bila masih dipakai). Cek statis kurung/string; belum dikompilasi/diuji di perangkat.

- 0.9.44/55: wizard instance — langkah MODPACK kini menampilkan ikon (Coil AsyncImage, 44dp) + nama + deskripsi tiap modpack Modrinth; langkah LOADER memeriksa dukungan loader untuk versi Minecraft terpilih (Fabric via fabricGames, Quilt via quiltGames, Forge via forgeVersionsFor, NeoForge via neoForgeVersionsFor, paralel di LaunchedEffect(selected?.id)) dan MENYEMBUNYIKAN chip loader yang tidak didukung versi itu (mis. Fabric untuk MC lama); loader terpilih di-reset ke Vanilla bila jadi tidak didukung; selama pemeriksaan hanya Vanilla + indikator; kegagalan jaringan tidak menyembunyikan opsi (ditandai catatan jujur). Cek statis kurung/string; belum dikompilasi/diuji di perangkat.

- 0.9.43/54: fix compile CI 0.9.41/0.9.42 — `AxelApplication.kt` memanggil stub Pojav dengan nama penuh `net.kdt.pojavlaunch.ExitActivity.init(...)` yang menghasilkan `Unresolved reference 'net'`; kini memakai `import net.kdt.pojavlaunch.ExitActivity` lalu `ExitActivity.init(applicationContext)`. Workflow CI kini menampilkan baris error kompilasi sebagai anotasi `::error::` dan mengunggah `build.log` saat gagal. Cek statis kurung/string; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.42/53: tab `Mod` di sidebar (MainTab.MOD + ikon kotak-plus + ModBrowserPanel) untuk mencari mod di Modrinth (facets project_type:mod + versions + kategori loader instance), memilih instance tujuan (dropdown; instance Vanilla ditolak dengan pesan jujur), dan mengunduh mod beserta dependensi WAJIB: `ModrinthClient.resolveModInstall` mengambil versi terbaru yang cocok (game_versions + loaders), menelusuri `dependencies` (version_id dikunci/diperiksa kompatibilitas, fallback ke versi kompatibel terbaru; project_id dicari dari versionById bila kosong), mencegah siklus/duplikat (visited + batas 40 dependensi/kedalaman 6), mencatat dependensi opsional yang tidak diunduh otomatis + peringatan dependensi tanpa versi cocok. `ModBrowserPanel` berupa SATU LazyColumn scrollable berisi pemilih instance, pencarian, daftar unduhan (progress per file via StateFlow, bisa dibatalkan, file .part dipertahankan, skip bila file dengan ukuran sama sudah ada, nama file disanitasi + wajib .jar), hasil pencarian (ikon Coil, deskripsi, jumlah unduhan), dan daftar mod terpasang di instance terpilih (`InstanceRepository.listMods`). Setelah unduhan selesai: `refreshModCount` + `vm.refresh()`. DTO ModVersion ditambah project_id/dependencies, ModFile.primary; ModProject + project()/versionById(). Cek statis kurung/string; BELUM dikompilasi/diuji di perangkat.

- 0.9.41/52: perbaikan game force close (keluar sendiri) — akar masalah: biner Pojav `libpojavexec.so` memanggil `nominal_exit` (dipicu SIGABRT/exit JVM/game) yang me-dereference `exitTrap_jvm` NULL bila `setupExitMethod` tidak pernah dipanggil → SIGSEGV/force close. Perbaikan: (1) kelas stub `net/kdt/pojavlaunch/ExitActivity.java` (getAppContext + showExitMessage(Context,IZ)V mencatat ke logcat `AxelExit` + `filesDir/logs/axel-exit.txt`), di-init di `AxelApplication`, keep rule ProGuard `net.kdt.pojavlaunch.**`; (2) `axel_bridge.cpp`: `ensurePojavRegistered` memanggil `JREUtils_setupExitMethod`, `installExitHooks` memuat `libbytehook.so` + `libexithook.so` lalu `initializeHooks`, preload GLOBAL renderer (`libgl4es_114.so`/`libOSMesa.so`) sebelum JVM, preload `libopenal.so`, `critical_send_screen_size` sebelum `setupBridgeWindow`, status engine jujur + fallback ke mesin Axel bila bridge Pojav tidak ada; (3) `RuntimeManager.buildLaunchSpec`: `archLib` mengikuti JVM terpilih, `-Dorg.lwjgl.opengl.libname` ikut renderer, `client.jar` di belakang library Mojang (urutan Pojav), `listOfNotNull` untuk path, args `-Duser.language`/`-Duser.timezone`/`-Dpojav.path.minecraft`/`-Dpojav.path.private.account`/`-Dext.net.resolvPath` (+ tulis `runtime/resolv.conf` 8.8.8.8/8.8.4.4), env `MESA_GLSL_CACHE_DIR`/`force_glsl_extensions_warn`/`allow_higher_compat_version`/`allow_glsl_extension_directive_midshader`/`MESA_LOADER_DRIVER_OVERRIDE=zink`/`VTEST_SOCKET_NAME`/`PATH` (+ `POJAV_EMUI_ITERATOR_MITIGATE=1` di Huawei/Honor); (4) `GameSettings.applyWindowOptions` menulis `fullscreen:off/overrideWidth/overrideHeight` ke options.txt (dipanggil `GameLaunchPanel`), `GameScreen` memanggil `holder.setFixedSize(winW, winH)` saat surface dibuat; (5) tombol `Keluar` di `GameScreen` saat JVM berjalan kini membuka dialog konfirmasi `Tutup paksa aplikasi?` (Proses.killProcess) alih-alih menghancurkan Surface yang masih dipakai native. Cek statis kurung/string seimbang, simbol native diverifikasi ada di .so bundel; BELUM dikompilasi/diuji di perangkat.

- 0.9.40/51: pencarian lagu DI DALAM game — panel `InGameMusicControls` di `GameScreen.kt` kini punya kolom `Cari lagu/artis…` + tombol `Cari` (`controller.search`), indikator `Mencari di YouTube Music…`, daftar hasil `LazyColumn` (tinggi maks 150dp, panel bisa di-scroll, tinggi kartu maks 330dp) dengan tombol ▶ putar (`controller.playTrack`) dan ＋ tambah ke playlist (`controller.addToPlaylist`, ✓ bila sudah ada), serta tombol `Tutup` hasil (`controller.clearSearch`). Warna teks/field dibuat terang agar terbaca di kartu gelap. Cek statis kurung/string; BELUM dikompilasi/diuji di perangkat.

- 0.9.39/50: kontrol musik DI DALAM game — `GameScreen` menerima parameter opsional `musicController` (`MainActivity` meneruskan `musicController`); tombol `♪` di kanan atas layar game membuka panel mini-player `InGameMusicControls` berisi judul/artis, ⏮ sebelumnya, ▶/⏸ putar-jeda, ⏭ berikutnya, ⏹ berhenti, slider posisi (seek), dan slider volume (0–100%). `MusicPlayerController` menambah `stop()` (menghentikan stream, posisi kembali ke awal, playlist tetap tersimpan). Panel digambar di atas `TouchOverlay` sehingga sentuhan pada panel tidak bocor ke game. Cek statis kurung/string; BELUM dikompilasi/diuji di perangkat.

- 0.9.38/49: fix compile CI 0.9.37 — helper `poly` di `TouchOverlay.kt` diubah menerima `vararg Float` (sebelumnya `List<Pair<Float, Float>>` sehingga pemanggilan ikon Attack/Jump/Sneak/Fly gagal `Argument type mismatch`). Cek statis kurung/string; BELUM dikompilasi/diuji di perangkat.

- 0.9.37/48: perbaikan peluncuran + overlay kontrol gaya Bedrock + Music Player scrollable + skin Steve resmi — `RuntimeManager` default `AXEL_ENGINE=pojav` (VMLauncher Pojav/JLI_Launch sebagai jalur utama; mesin Axel tetap opsional lewat `axel`); `axel_bridge.cpp` sendInput case 7/8 = MOUSE_DOWN/MOUSE_UP (a=0 kiri/1 kanan) + `NativeBridge.InputEvent.MOUSE_DOWN/MOUSE_UP`. `OverlayFeature` menambah `ATTACK` & `INTERACT`; `OverlayTheme.defaultLayout()` disusun ulang (joystick besar kiri, Sprint/Attack tengah-kanan, Jump/Sneak/Interact kanan, Hotbar 1–9 bawah; DPAD & gesture kamera tetap ada tapi default tersembunyi); `ControlPrefs` migrasi `layoutVersion`/`featuresVersion`=2 (reset tata letak lama, tambah tombol baru ke fitur pengguna lama). `TouchOverlay` digambar ulang: ikon Canvas (chevron Sprint, pedang Attack, panah Jump/Sneak, bidik Interact, peti Inventory, dll), joystick kotak dengan knob mengikuti jari, d-pad arah, hotbar slot aktif putih; mode editor memakai `awaitEachGesture`+konsumi pointer (mulai geser segera tanpa slop, update real-time) dan `rememberUpdatedState` di `ControlPanel`/editor agar closure tema tidak basi (penyebab tombol susah digeser). `GameScreen`: joystick/d-pad → KEY W/A/S/D, Attack → mouse kiri, Interact → mouse kanan, hotbar → key 1–9 (49..57); fallback `else -> 32` dihapus. `MusicPanel` dibungkus `verticalScroll` + daftar hasil/playlist tinggi tetap 360dp dengan `LazyColumn` weight. `assets/skins/steve.png` diganti skin Steve resmi 64x64 unggahan pengguna; UV `skinTexRect` diverifikasi sesuai layout skin. Cek statis kurung/string; BELUM dikompilasi/diuji di perangkat.

- 0.9.36/47: bar progres unduhan di bagian bawah layar launcher (`DownloadBottomBar` di MainActivity, di luar konten tab sehingga tampil di semua tab selama unduhan berjalan; menampilkan judul/fase, progress bar + persen, tombol Batalkan saat berjalan, dan tombol Tutup saat selesai/gagal/batal; `vm.refresh()` otomatis saat unduhan selesai; tersembunyi saat GameScreen fullscreen). Cek statis kurung; BELUM dikompilasi/diuji di perangkat.

- 0.9.35/46: unduhan latar belakang + percepatan + simpan di Android/data — `InstanceDownloader` (object ber-scope aplikasi, StateFlow state unduhan, memindahkan alur unduh dari wizard; tombol batal mempertahankan .part) dan `MinecraftDownloadService` (foreground service tipe dataSync, channel `axel_download`, notifikasi progres/selesai/gagal/batal); manifest menambah izin FOREGROUND_SERVICE, FOREGROUND_SERVICE_DATA_SYNC, POST_NOTIFICATIONS + deklarasi service. `AxelApplication`: storageRoot = getExternalFilesDir(null) ?: filesDir untuk minecraftRoot dan InstanceRepository; runtimeRoot tetap filesDir/runtime; migrasi sekali jalan minecraft/ & instances/ dari filesDir (streaming 64 KB, sumber dihapus hanya bila semua file tersalin, marker `.migrated-from-internal-v1`, join maks 1,5 dtk di onCreate lalu lanjut thread latar). `MojangClient`: unduhan aset paralel 12 worker & library 8 worker (`runParallel`), retry 3x + resume HTTP Range, .part dipertahankan; OkHttp pool diperbesar (maxRequests 64, perHost 16, ConnectionPool 24). Wizard: start unduh lewat service, mengamati `InstanceDownloader.state`, minta izin notifikasi Android 13+, langsung menampilkan unduhan aktif bila wizard dibuka lagi. Fix kompilasi 0.9.34: `MicrosoftAuth.pollAndSignIn` return type + koma `GameSettings`. Cek statis kurung/string; BELUM dikompilasi/diuji di perangkat.

- 0.9.34/45: login akun Minecraft Microsoft — file baru `feature/account/MicrosoftAuth.kt` (device code login.live.com MBI_SSL + polling, refresh token, Xbox Live `t=`/`d=`, XSTS + terjemahan XErr, login_with_xbox, profil; MicrosoftAccountStore di prefs `axel_ms_account`) dan `MicrosoftLoginDialog.kt` (login Microsoft dengan kode + salin/buka browser/polling/batal, opsi offline, logout). `RuntimeManager.buildLaunchSpec` menerima parameter opsional `accessToken`/`uuid`/`userType` (default offline lama); `GameLaunchPanel` menerima `msAccount`/`onAccountUpdated`, me-refresh token kedaluwarsa sebelum meluncur, dan memakai username/UUID/token asli + `--userType msa`. MainActivity memuat akun dari prefs, refresh saat start bila kedaluwarsa, menampilkan nama akun Microsoft di sidebar/Setting/avatar, dan memakai `MicrosoftLoginDialog`. Cek statis kurung/string lolos; BELUM dikompilasi/diuji di perangkat.

- 0.9.33/44: pembersihan teks UI — paragraf penjelasan panjang dihapus/dipendekkan di About, panel Mainkan (jvmUsed/mojangFilesComplete), GameScreen gagal, Music, Kontrol, Setting, login dialog, dan deskripsi renderer. Status/error penting tetap ada. Cek statis kurung; BELUM dikompilasi/diuji.

- 0.9.32/43: fix compile CI 0.9.31 — import ColorDrawable diperbaiki ke `android.graphics.drawable.ColorDrawable` di GameScreen.kt dan ControlPanel.kt.

- 0.9.31/42: saat bermain hanya GameScreen yang dikomposisi — MainActivity menahan sesi game di `activeGame` (ActiveGame args/env/warnings) lewat callback `onStartGame` dari GameLaunchPanel; seluruh UI launcher (rail, kolom profil, kartu, background dinamis) berhenti dirender/dikomposisi selama game jalan, lalu panel Mainkan dipasang ulang & refresh status saat keluar. Fallback tanpa callback tetap merender GameScreen di tempat. Cek statis kurung/string; BELUM dikompilasi/diuji di perangkat.

- 0.9.30/41: game dibuka dalam Dialog layar penuh (menutupi rail/judul launcher, status & nav bar disembunyikan lewat WindowInsetsController, keep screen on, cutout short edges, Back ditelan); editor kontrol layar penuh (tombol Kontrol -> "⛶ Atur Kontrol di Layar Penuh") dengan latar kisi bantu, geser tombol 1:1 di ukuran layar asli, tombol tersorot (selectedFeature) + slider ukuran per tombol 40-150dp, reset posisi, selesai. Cek statis kurung/string; BELUM dikompilasi/diuji di perangkat.

- 0.9.29/40: fix peluncuran "kelas utama tidak ditemukan" (resolusi mainClass JNI via system class loader + fallback URLClassLoader dari AXEL_CLASSPATH + log diagnostik), status playable memvalidasi isi client.jar (`jarContainsClass`), tombol/autoPlay tidak menjebak saat JVM sudah terpakai (`jvmUsed`/`nativeIsJvmUsed`, UI force stop), `ensureMojangFiles` unduh ulang client.jar rusak, entri library ber-classifier tidak dianggap jar classpath; Music Player diganti total ke YouTube Music (NewPipeExtractor v0.27.1 + desugaring, UI cari + hasil + playlist, ExoPlayer stream audio YT Music). Cek statis kurung/string seimbang + simbol JNI cocok; BELUM dikompilasi/diuji di perangkat.

- 0.9.28/39: fix compile CI 0.9.27 — import `MojangClient` yang hilang di `GameLaunchPanel.kt` (anchor patch sebelumnya tidak cocok) ditambahkan; audit statis menyeluruh: semua import internal ter-resolve, tanda tangan `status`/`buildLaunchSpec` cocok semua pemanggil, simbol JNI utuh, kurung seimbang di 34 file.\n\n- 0.9.27/38: fix compile CI 0.9.26 (`getOrDefault(false)` di AccountSkinLoader) + fix bug nyata natives-linux: `MojangClient.downloadLibraries` kini mendukung library ber-classifier format Mojang modern (`group:artifact:version:natives-linux` disimpan sebagai `$artifact-$version-$classifier.jar`, tidak lagi dilewati/ditimpa) sehingga natives-linux ✓ untuk MC 1.20+; GameLaunchPanel menerima `mojangClient`, otomatis melengkapi file Mojang (client/assets/libraries/natives via `ensureMojangFiles`) + memasang runtime bawaan walau panel dibuka manual (tidak lagi bergantung `mojangFilesComplete`), tombol "🔧 Perbaiki file otomatis" di cabang file belum lengkap, autoPlay tidak dikonsumsi sebelum persiapan selesai.

- 0.9.26/37: avatar beranda jadi model 3D basic bertekstur skin Minecraft 64x64 (`feature/account/AccountSkinLoader.kt`): lookup publik Mojang berdasarkan nama player (api.mojang.com → sessionserver → textures.minecraft.net), cache `filesDir/skins/<nama>.png` 24 jam; nama kosong/Steve/gagal → skin Steve bawaan `assets/skins/steve.png` (dibuat prosedural, format skin 64x64, skin 64x32 dilengkapi). Render wajah bertekstur per-piksel + backface culling + RLE per baris, drag rotasi tetap. Tombol Setting kanan atas jadi `SettingsGearButton` 48dp tanpa ripple (respons langsung). Wizard instance: opsi RAM & resolusi dihapus dari popup — RAM otomatis lewat `MemoryGuard.recommendedHeapMb(inspect(context))`, resolusi default Instance (diatur di Setting/Manage).

- 0.9.25/36: fix compile CI 0.9.24 — SettingsPanel: `fun cardColors()` lokal (memanggil @Composable CardDefaults.cardColors di fungsi non-@Composable) diganti `val cardColors = CardDefaults.cardColors(...)`; TouchOverlay memakai `theme.layoutFor(OverlayFeature.HOTBAR)` (fungsi `layoutOf` tidak ada). Cek statis lolos.

- 0.9.24/35: permintaan pengguna — HAPUS TOTAL SISTEM AOE (`core/optimal/*` dan
  `feature/dashboard/PerformanceDashboard.kt` dihapus, OptimizationEngine keluar
  dari AxelApplication, LaunchProfile memakai MemoryGuard/RamPreset + argumen JVM
  dasar, keep rule ProGuard optimal dibuang); sidebar baru: Instance, Music,
  Kontrol, About di paling bawah; tab Mainkan & Dashboard dihapus, Setting pindah
  ke ikon gear kanan atas; kata-kata/kutipan dihapus; panel Mainkan dibuka dari
  PLAY instance/wizard (autoPlay menunggu status playable); Setting berisi
  Akun/Background, Resolusi Game (preset + W/H kustom), Batas FPS, Renderer
  Grafis (opengles3/opengles2/vulkan eksperimental), Kustomisasi Kontrol; music
  player nyata (ExoPlayer, pilih lagu lokal SAF, playlist+volume tersimpan,
  lanjut antar tab); kontrol sentuh bisa digeser di pratinjau + tambah/hapus
  tombol (CHAT/DROP/F5/ESC) dengan penyimpanan ControlPrefs; MinecraftProfiles
  dst. dihapus; README/AGENTS diperbarui. Cek statis string/brace/kurung lolos,
  belum dikompilasi di CI.

- 0.9.23/34: MESIN PELUNCUR AXEL SENDIRI (adopsi bridge Pojav, ganti mesin peluncur) — axel_bridge.cpp: runAxelLaunch jadi jalur utama: JNI_CreateJavaVM + panggil mainClass.main(String[]) lewat JNI (tanpa VMLauncher/JLI_Launch), pemuat minimal loadMinimalJreLibs (hanya libjli/libjava/libverify/libjvm), opsi dari AOE/Kotlin diteruskan dengan java.class.path dari AXEL_CLASSPATH, cleanup releaseBridgeWindow + GlobalRef surface; VMLauncher Pojav (runPojavLaunch/launchViaPojav) jadi fallback otomatis bila JNI_CreateJavaVM gagal atau AXEL_ENGINE=pojav; redirect log JVM sekali untuk kedua mesin (g_outputRedirected); penjaga g_vmCreated. RuntimeManager menambah env AXEL_ENGINE=axel. README/AGENTS diperbarui. Cek kurung stripper C++/Kotlin: seimbang.

- 0.9.46/57: SELURUH teks UI, pesan error, notifikasi, dan status JNI (prefix STARTING/PREPARING/LOADING_JVM/CREATING_JVM/RUNNING/FINISHED/FAILED/NOT_AVAILABLE/ALREADY_RUNNING/FALLBACK + `Ready.`) diganti ke bahasa Inggris; semua emoji UI diganti ikon vektor minimalis buatan sendiri di `feature/ui/MinimalIcons.kt` (`MinimalIcon`, `IconLabel`, enum `MinimalIconKind`). Teks "geser untuk memutar", paragraf RAM/resolusi/FPS di wizard, dan disclaimer YouTube Music dihapus. Kontrol overlay `FLY` dan `HOTBAR` dihapus dari `OverlayFeature` (migrasi `ControlPrefs` ke layout/fitur versi 3, nilai lama dibuang lewat `coerceInputValues`); hotbar Minecraft kini bisa diketuk langsung di zona transparan bawah-tengah layar (9 kolom → key 1–9). `GameScreen` tetap menerima prefix status lama untuk kompatibilitas. Cek statis kurung/string; belum dikompilasi/diuji di perangkat.

- 0.9.47/58: penghematan ukuran & pembersihan kode mati — file tak terpakai `feature/music/MusicStreamResolver.kt` dan `feature/modrinth/DownloadQueue.kt` dihapus; dependency tak terpakai `navigation-compose` dan `media3-session` dihapus dari `app/build.gradle.kts`/`libs.versions.toml`; build debug kini R8 (`isMinifyEnabled = true`, `isShrinkResources = true`, `proguard-rules.pro`) dengan keep rule tambahan untuk model serialisasi `OverlayFeature`/`ControlButtonLayout`/`OverlayTheme`/`Fabric*`/`LoaderProfile`; helper `labelFor` yang tak terpakai di `TouchOverlay.kt` dihapus. Runtime bawaan `assets/pojav-runtime/` (JRE17/JRE21 + bridge arm64-v8a) TETAP dibundel utuh di APK dan `installBundledRuntime` tidak diubah. Cek statis kurung/string; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.48/59: perbaikan Minecraft 1.12 keluar sendiri + Size 0.0 MB — Minecraft ≤1.16.5 butuh Java 8, jadi ditambah dukungan **JRE8 Android** (`PojavRuntimeInstaller.downloadAndInstallJre8` + `jre8Dir`/`isJre8Installed`; URL per-ABI dari rilis `AngelAuraMC/angelauramc-openjdk-build` tag `download_jre8`, diverifikasi berisi `lib/aarch64/server/libjvm.so` Java 8u482; rilis `jre8-40df388` repo Pojav lama ternyata berisi `.dylib` macOS/iOS sehingga tidak dipakai). `RuntimeStatus` menambah `requiredJava` dari `version.json` (`javaVersion.majorVersion`, json lama tanpa field = 8); `status()` mewajibkan JRE yang sesuai; `buildLaunchSpec` memilih `runtime/jre8` untuk ≤8 / JRE21 untuk ≥21 / JRE17 default + warning jujur bila JRE kurang, melewati library `org.lwjgl*` Mojang (Pojav sudah membawa fork LWJGL3 + lwjglx LWJGL2 di `lwjgl-glfw-classes.jar`), dan mengekspansi `minecraftArguments` (placeholder `${...}` diganti per-token) untuk versi lama; `GameLaunchPanel` mengunduh JRE8 otomatis saat `requiredJava ≤ 8` dan label tombol menyesuaikan; `InstanceRepository.instanceSizeBytes` kini menghitung folder instance + file Minecraft bersama (`minecraftRoot/<versi>`, `assets`, `libraries`) sehingga pil Size tidak 0.0 MB. Cek statis kurung/string seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.49/60: JRE8 offline + fix Fabric + log crash yang bisa disalin — `assets/pojav-runtime/jre8/arm64.tar.xz` (28 MB, AngelAuraMC, Java 8u482) dibundel dan `installBundledRuntime` mengekstraknya ke `runtime/jre8` (marker `.bundled-pojav-v3`, syarat parsial ikut `isJre8Installed()`). **Fix Fabric/Quilt**: `RuntimeManager.buildLaunchSpec` tidak lagi memasukkan `game/mods/*.jar` ke classpath JVM bila ada `LoaderProfile` yang cocok — loader membaca sendiri `game/mods` dan me-remap/Mixin (mod di classpath sistem dimuat app classloader tanpa remapping → crash); warning jujur untuk Forge/NeoForge (prosesor installer tidak dijalankan di Android). **Paritas Pojav** (koreksi 0.9.48): library utama `org.lwjgl*` Mojang ikut classpath SETELAH `lwjgl-glfw-classes.jar` (Pojav asli menyertakannya), tambah `-Djna.tmpdir`, `-Dorg.lwjgl.system.SharedLibraryExtractPath`, `-Dio.netty.native.workdir`, `-Dminecraft.launcher.brand=AxelLauncher`, `-Dminecraft.launcher.version`, dan game args `--clientId ""` / `--xuid ""`. **Log crash**: `ExitActivity.showExitMessage` menulis laporan (waktu, kode, sinyal, ekor terbaru `axel-jvm.log`) ke `<storageRoot>/logs/axel-last-exit.txt`; `axel_bridge.cpp` menambah `writeCrashReport` yang menulis `<gameDir>/logs/axel-crash.txt` di semua jalur gagal (prepareLaunch, VMLauncher rc!=0, exception, JNI_CreateJavaVM gagal, main error, startGame awal); `GameLaunchPanel` menampilkan kartu "Last game crash log" + tombol Copy log (clipboard) / Dismiss. Cek statis kurung/string seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.50/61: **Modpack dipisah dari wizard New Instance** — tombol `Modpack` (ExtendedFAB ikon paket) di sebelah tombol `+` pada tab Instance membuka `feature/modrinth/ModpackDialog.kt` (wizard instance tidak lagi punya langkah/section Modpack; parameter `modrinth` dihapus dari `CreateInstanceWizard`). Alur dialog: (1) cari/jelajah modpack Modrinth (`searchModpacks(query, limit, offset, gameVersion, loader)` + filter loader Any/Fabric/Quilt/Forge/NeoForge + dropdown versi Minecraft dari manifest Mojang 80 teratas, otomatis cari teratas berdasarkan unduhan saat dibuka, tombol Load more); (2) konfigurasi: pilih versi modpack (difilter versi MC + loader), pilih versi Minecraft yang didukung versi itu, pilih modloader (Fabric/Quilt/Forge/NeoForge, default Fabric, peringatan jujur untuk Forge/NeoForge karena prosesor installer tidak dijalankan), pilih versi loader (diambil dari `ModLoaderClient`, default terbaru), nama instance bisa diedit, ringkasan, INSTALL MODPACK; (3) progres unduhan lewat `InstanceDownloader` (Cancel/Resume/Close). `.mrpack` kini benar-benar diekstrak oleh `ModrinthClient.installMrpack`: membaca `modrinth.index.json`, mengunduh file client (`env.client != "unsupported"`) secara streaming + verifikasi SHA-1 + `.part` + `ensureActive`, melewati file yang sudah ada dengan ukuran sama, menyalin `overrides/` dan `client-overrides/` ke folder game, menolak path traversal; `InstallRequest.modpackVersionId` memilih versi persis (`downloadModpackVersionFile`, fallback `downloadLatestModpackFile` bila null) dan `MinecraftDownloadService` meneruskan `EXTRA_MODPACK_VERSION_ID`. Cek statis kurung/string seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.51/62: **Impor file modpack di dialog Modpack** — tombol `Import file` di langkah 1 membuka pemilih dokumen (SAF, `*/*`); file disalin streaming ke `cacheDir/modpack-import/` lalu dideteksi oleh `feature/modrinth/LocalModpack.kt` (`inspectLocalPack` + `installLocalPack`, enum `LocalPackFormat`). Format didukung: **Modrinth .mrpack** (`modrinth.index.json`, dependencies minecraft/fabric-loader/quilt-loader/forge/neoforge), **CurseForge zip** (`manifest.json` + `overrides/`; daftar file ID CurseForge TIDAK diunduh otomatis karena API-nya butuh key — dicatat jujur, hanya overrides/ + mod jar di overrides/mods yang dipasang), **MultiMC/Prism export zip** (`mmc-pack.json` atau `patches/*.json` + `instance.cfg`, konten dari `minecraft/`/`.minecraft/` atau folder konten whitelist), dan **zip mods/overrides biasa** (tanpa manifest; MC version + loader dipilih manual). Alur: langkah 3 (Import Modpack) menampilkan format, jumlah file konten, catatan jujur; versi MC terdeteksi dikunci, loader/versi loader terdeteksi diprioritaskan di daftar (fallback tetap bisa lanjut dengan versi terdeteksi bila metadata loader gagal); untuk zip biasa pengguna memilih versi MC (manifest Mojang) + loader (Fabric/Quilt/Forge/NeoForge) + versi loader; nama instance bisa diedit; `INSTALL MODPACK` membuat instance lalu memanggil `MinecraftDownloadService`. `InstallRequest` menambah `localModpackPath`/`localModpackFormat` (extras service `EXTRA_LOCAL_PACK_PATH`/`EXTRA_LOCAL_PACK_FORMAT`); `InstanceDownloader` memakai file lokal (tanpa unduh .mrpack), memanggil `modrinth.installMrpack` untuk .mrpack atau `installLocalPack` (streaming 64 KB, proteksi path traversal) untuk format lain, lalu menghapus file impor sementara setelah sukses. File impor cache lama (> 6 jam) dibersihkan saat impor berikutnya; file dihapus saat dialog ditutup/batal/done (kecuali unduhan masih berjalan). Cek statis kurung/string seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.52/63: fix kompilasi CI 0.9.51 — tambah import `java.util.zip.ZipEntry` yang hilang di `feature/modrinth/LocalModpack.kt` (error `Unresolved reference 'ZipEntry'` + error turunan di `installLocalPack`). Cek statis kurung/string seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.53/64: fix kompilasi CI 0.9.52 — tipe `work` di `LocalModpack.installLocalPack` dibetulkan dari `ArrayList<Pair<ZipEntry, String>>` menjadi `ArrayList<Pair<ZipEntry, File>>` (error argument type mismatch + `parentFile` unresolved). Cek statis kurung/string seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.54/65: **Tombol kustom dengan keybind** — bagian "Custom buttons (keybind)" di panel Kontrol (tab Kontrol & Setting): tombol `Add button` membuka dialog label (opsional, maks 10 karakter) + keybind; keybind bisa ditangkap dari keyboard fisik (keycode Android dipetakan ke keycode GLFW lewat `KeyBindings.fromAndroidKeyCode`) atau dipilih dari daftar preset (Space, Shift/Ctrl/Alt, Tab/Enter/Esc, F1–F12, A–Z, 0–9, tanda baca, panah, Home/End/PgUp/PgDn, Ins/Del); maksimal 12 tombol kustom (`MAX_CUSTOM_BUTTONS`). Model `@Serializable CustomButton(id, label, keyCode, offsetXFraction, offsetYFraction, sizeDp, opacity)` disimpan di prefs `axel_touch` key `customButtonsJson` (`ControlPrefs.loadCustomButtons/saveCustomButtons`, validasi + data rusak dibuang). `TouchOverlay` menerima `customButtons` + callback `onCustomButton/onSelectCustom/onCustomMove/selectedCustomId` dan menggambar `CustomOverlayButton` (label + nama tombol); pratinjau panel dan editor layar penuh bisa menggeser + mengatur ukuran (Reset Positions ikut mengembalikan posisi tombol kustom ke slot default); `GameScreen` mengirim keybind lewat `NativeBridge.sendInput(KEY_DOWN/KEY_UP, keyCode)` saat tombol ditekan/dilepas. ProGuard keep `CustomButton`. Cek statis kurung/string seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.55/66: fix kompilasi CI 0.9.54 — hapus import `androidx.compose.ui.input.key.nativeKeyEvent` di `ControlPanel.kt` (Unresolved reference; `nativeKeyEvent` adalah properti anggota `KeyEvent`, bukan extension). Cek statis kurung/string seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.56/67: **Ikon aplikasi baru** — logo "AX" merah di kotak gelap (dari `uploads/untitled.png`) dijadikan ikon launcher: PNG legacy `mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher.png` + `ic_launcher_round.png` (mask lingkaran) + `ic_launcher_foreground.png` (kanvas adaptive 108dp, logo 56dp di tengah), `mipmap-anydpi-v26/ic_launcher.xml` + `ic_launcher_round.xml` (background `@color/ic_launcher_background` #F44336 + foreground), `values/colors.xml`, manifest `android:icon="@mipmap/ic_launcher"` + `android:roundIcon="@mipmap/ic_launcher_round"`; vektor lama `drawable/ic_launcher.xml` dihapus. Cek statis: XML valid, dimensi PNG sesuai; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.60/71: **Kontrol default baru + editor ringkas + kamera sambil menahan tombol + OptiFine** - `OverlayConfig.kt`: enum `OverlayFeature.DEBUG` (F3, GLFW 292) dan `COMMAND` (/, GLFW 47); `defaultVisible` = JOYSTICK, ATTACK, INTERACT, JUMP, SNEAK, INVENTORY, PAUSE, DEBUG, PERSPECTIVE, COMMAND; `extraButtons` = SPRINT, DPAD, CAMERA_GESTURE, CHAT, DROP; tata letak default baru (joystick besar kiri, Attack/Interact kanan-tengah, Jump/Sneak kanan, Inventory kiri-bawah, bar ESC/CMD/F3/F5 bawah); `ControlPrefs` versi 4 mereset tata letak & fitur lama sekali ke default baru. `TouchOverlay.kt`: joystick tidak lagi berubah warna/ukuran/bingkai saat dipakai (knob tetap `accent alpha 0.55`); tombol biasa & tombol kustom kini memakai `awaitEachGesture` sendiri: tekan langsung mengaktifkan tombol, geser jari melewati touch slop memanggil `onCameraDrag(dx, dy)` sehingga kamera berputar sambil tombol (mis. Attack untuk mining/aim) tetap ditekan; lepas jari = tombol lepas; area kamera `GameScreen` memakai `rotateCamera` bersama (kursor GLFW persisten, `screenHeightPx` via `onSizeChanged`) dan pelacakan jari yang lebih tahan multi-touch. `ControlPanel.kt`: kartu editor layar penuh bisa di-Minimize/Expand; tombol `Add button` membuka grid `OverlayFeature` untuk menampilkan/menyembunyikan tombol + tombol kustom keybind; baris fitur dipecah maks 4 per baris; label Debug (F3)/Command (/). **OptiFine**: `LoaderType.OPTIFINE` di wizard instance (`ModLoaderClient.optifineVersionsFor` membaca https://optifine.net/downloads, buang preview; `installOptiFine` unduh installer resmi via adloadx/downloadx dengan Referer, validasi `optifine/OptiFineTweaker.class`, ekstrak `launchwrapper-of` streaming 64 KB; MC ≤1.12 boleh tanpa launchwrapper-of karena Mojang sudah membawa launchwrapper; profil loader `mainClass=net.minecraft.launchwrapper.Launch`, `--tweakClass optifine.OptiFineTweaker`); `InstanceDownloader` memanggilnya; `RuntimeManager` memberi peringatan jujur shader/performa mungkin tidak jalan di Pojav/GL4ES; `ModBrowserPanel` menolak mod Modrinth untuk instance OptiFine. Cek statis kurung/string seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.59/70: **Klik kiri/kanan hanya lewat tombol kontrol** — handler kamera `GameScreen.kt` tidak lagi memicu klik dari layar: logika tahan 300 ms (klik kiri) dan ketuk cepat <150 ms (klik kanan) dihapus beserta impor `coroutineScope`/`launch` yang tak terpakai; area kamera hanya mengirim `TOUCH_MOVE` untuk memutar kamera (delta relatif, restart tracking saat jumlah jari berubah). Klik kiri = tombol overlay ATTACK, klik kanan = INTERACT (sama seperti sebelumnya). Cek statis kurung/string seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.58/69: **Kamera sentuh gaya Pojav + resolusi fullscreen + tombol musik bisa digeser** — `GameScreen.kt`: handler kamera diganti dari `detectDragGestures` (TOUCH_DOWN/MOVE/UP + klik kiri saat mulai drag) menjadi `awaitEachGesture` dengan delta relatif (sensitivitas 1.4 * 1080/tinggi view), kursor GLFW persisten tak di-clamp, `TOUCH_MOVE` saja saat menggeser, restart tracking tanpa lompatan saat jumlah jari berubah, tahan 300 ms = klik kiri, ketuk cepat <150 ms (gerak ≤9dp) = klik kanan; bar status/Exit atas layar dihapus; `LaunchedEffect(finished)` otomatis `onExit()` saat JVM selesai normal; `BackHandler` mengembalikan ke launcher bila tidak berjalan atau menampilkan konfirmasi keluar paksa saat JVM berjalan; dialog fullscreen memakai `setLayout(MATCH_PARENT, MATCH_PARENT)`. `InGameMusicControls` kini panel `BoxWithConstraints` penuh dengan tombol musik yang bisa digeser (fraction posisi disimpan di `ControlPrefs.loadMusicPillPosition/saveMusicPillPosition`, prefs `axel_touch` key `musicPillX/musicPillY`), tap = buka panel, drag = pindah posisi (clamp ke layar), panel terbuka mengikuti posisi tombol. **Resolusi fullscreen**: `GameSettings.effectiveFullscreenResolution` menghitung ukuran render dari tinggi pilihan Setting + rasio layar perangkat; `GameLaunchPanel` memakainya untuk `applyWindowOptions`, `buildLaunchSpec`, dan env `AXEL_WINDOW_WIDTH/HEIGHT`; `MainActivity` Settings menampilkan render efektif fullscreen dan hanya menerima kustom tinggi (lebar mengikuti rasio layar). `ManageInstanceCard` menghapus field Width/Height (resolusi hanya di Setting; field JSON lama dipertahankan demi kompatibilitas). Cek statis kurung/string seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.57/68: **Fix JRE8 `libnet.so not found` saat `System.loadLibrary("nio")`** — akar masalah: `loadJreNativeLibs` di `axel_bridge.cpp` memuat semua .so JRE sekali jalan dalam urutan `readdir` acak; ELF JRE8 memakai DT_NEEDED polos (libjvm <- libverify <- libjava <- libnet <- libnio) sehingga `libnet.so`/`libnio.so` gagal di-preload bila dependensinya belum termuat dan tidak pernah dicoba ulang; JVM lalu gagal `dlopen libnio.so: library "libnet.so" not found in namespace clns-9`. Perbaikan: helper `loadJreLibsOrdered` mengurutkan library inti (`jreLibRank`: libjli, libjvm, libverify, libjava, libzip, libnet, libnio, libmanagement, libinstrument, libjsig) lalu nama lain alfabetis, mencoba `dlopen RTLD_LAZY|RTLD_GLOBAL` dalam beberapa putaran (maks 8) sampai tidak ada kemajuan, dedup path, dan mencatat kegagalan dengan `ALOGE`; `loadMinimalJreLibs` (mesin Axel) kini memuat libjli -> libjvm -> libverify -> libjava -> libnet -> libnio -> libzip dengan urutan benar; `prepareLaunch` juga preload `libfreetype.so` dari lwjgl-bridge sebelum library JRE (kebutuhan libfontmanager). Cek statis kurung/string C++ seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.61/72: **Ikon aplikasi dirapikan (terinspirasi sketsa AX pengguna)** - ikon digambar ulang: huruf kapital "AX" tegas bersudut membulat (A dengan crossbar + X dua sapuan melengkung) bergradien merah (#FF7868 -> #DE3228) di atas kartu slate gelap bergradien (#32404C -> #131920) dengan bingkai merah tipis untuk varian legacy/round; 15 PNG (ic_launcher, ic_launcher_round, ic_launcher_foreground pada mdpi..xxxhdpi) dirender ulang (supersampling 4x). Adaptive icon: `drawable/ic_launcher_background.xml` (shape gradient #32404C -> #131920, angle 315) dipakai sebagai background di `mipmap-anydpi-v26/ic_launcher.xml` + `ic_launcher_round.xml`; `colors.xml` ic_launcher_background jadi #232C35 (fallback). Manifest tetap `@mipmap/ic_launcher` + `@mipmap/ic_launcher_round`. Cek statis: XML valid, dimensi PNG sesuai; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.62/73: **Fix tidak bisa mengetuk tombol menu Minecraft** - di `GameScreen.kt` area kamera mendeteksi ketukan singkat tanpa geser (`moved <= viewConfiguration.touchSlop` dan bukan multi-touch): kursor GLFW dipindah ke titik ketuk lalu dikirim `TOUCH_DOWN` + `TOUCH_UP` (klik kiri tepat di posisi ketuk, `TOUCH_DOWN` memanggil `critical_send_cursor_pos` + `critical_send_mouse_button` kiri), sehingga tombol menu GUI (Singleplayer/Multiplayer/Settings/dll) bisa langsung disentuh; `cursorX`/`cursorY` lokal disamakan ke titik ketuk agar drag kamera berikutnya tidak melompat. Geser jari tetap hanya memutar kamera (`TOUCH_MOVE`); tombol overlay Attack/Interact tetap klik di posisi kursor saat ini; multi-touch tidak memicu klik. Cek statis kurung/string seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.
- 0.9.63/74: **Deteksi menu vs in-game + sentuh adaptif + auto-hide status/nav bar + hapus tombol klik kiri/kanan** - `CallbackBridge.java` (ART) kini menyimpan `cursorGrabbed` dari `onGrabStateChanged(Z)` (dipanggil libpojavexec saat GLFW mengubah status grab kursor lewat `nativeSetGrabbing`) plus getter `isCursorGrabbed()` — deteksi ringan tanpa membaca memori game. `GameScreen.kt`: area kamera bercabang sesuai grab state — mode menu (tidak di-grab) mengirim kursor ke titik sentuh + `TOUCH_DOWN`, `TOUCH_MOVE` saat jari digeser (drag kursor/slider), `TOUCH_UP` saat dilepas; mode in-game (di-grab) hanya memutar kamera via `TOUCH_MOVE` dan ketukan TIDAK mengklik. Tombol `OverlayFeature.ATTACK`/`INTERACT` dihapus dari enum, layout default, ikon `TouchOverlay`, label `ControlPanel`, handler `GameScreen`, dan `ControlPrefs` naik ke versi 5 (reset sekali). Status bar & navbar disembunyikan otomatis dengan immersive sticky + disembunyikan ulang via listener fokus window & `setOnApplyWindowInsetsListener` di dialog GameScreen, dan `applyImmersiveMode()` di `MainActivity` (`onCreate` + `onWindowFocusChanged`). Cek statis kurung/string seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.
- 0.9.64/75: **Fix login Microsoft + skin ikut ter-update + login Ely.by + hapus tombol Import .zip** - `MicrosoftAuth.kt` diganti ke alur resmi OAuth2 v2 (`login.microsoftonline.com/consumers/oauth2/v2.0/devicecode` + `/token`, client ID publik PrismLauncher `c36a9fb6-4f2a-41ff-90bd-ae7cc92031eb`, scope `XboxLive.SignIn XboxLive.offline_access`), XBL coba `d=` lalu `t=` + header `x-xbl-contract-version: 1`, XSTS header sama, login MC coba `/launcher/login` lalu fallback `/authentication/login_with_xbox`, profil menyimpan `skinUrl`, refresh token ke endpoint v2, tombol Open browser memakai `verificationUriComplete`. `AccountSkinLoader.kt` ditulis ulang: muat langsung dari URL skin (Microsoft/Ely.by), Ely.by `/textures/<nama>`, lookup Mojang, cache per nama+hash URL + `clearCache`; `PlayerSkin` di `MainActivity` memuat ulang saat nama/URL/sumber/akun berubah dan cache dibersihkan saat login/ganti akun/offline. Login **Ely.by** baru (`ElyByAuth.kt`): `authserver.ely.by/auth/authenticate` + dukungan 2FA TOTP, `/auth/refresh`, token saja yang disimpan (prefs `axel_ely_account`, password tidak pernah disimpan), dialog `MicrosoftLoginDialog.kt` diperluas (form Ely.by + panel akun + logout terpisah), akun online saling eksklusif; `ensureAuthlibInjector` mengunduh authlib-injector resmi (verifikasi SHA-256, streaming 64 KB) ke `runtime/authlib-injector/authlib-injector.jar`, `RuntimeManager.buildLaunchSpec` menerima `authlibInjectorJar`/`authlibInjectorServer` dan menambah `-javaagent:<jar>=ely.by`, `GameLaunchPanel` menyiapkan injector sebelum meluncur dan memakai kredensial Ely (`userType=mojang`). Tombol **Import .zip** di tab Instance dihapus beserta `importLauncher` dan import coroutine yang tak terpakai. Cek statis kurung/string seimbang; endpoint authlib-injector & Ely.by dicek langsung; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.65/76: **Resolusi jadi slider persen 40–100% anti-gepeng + tombol menu tidak terblokir** - `LaunchSettings` mengganti `windowWidth/windowHeight` dengan `resolutionPercent` (default 100, clamp 40..100, prefs `resolutionPercent`; key lama dihapus saat simpan); UI Setting "Game Resolution" kini Slider kiri-kanan 40%–100% + label persen & ukuran render efektif (preset manual & input Height dihapus). `GameSettings.fullscreenResolution(context, percent)` (pengganti `effectiveFullscreenResolution`) memakai ukuran layar fisik penuh `WindowManager.maximumWindowMetrics` (API 30+) / `Display.getRealSize` (API <30) dengan fallback `displayMetrics`, lalu menskalakan lebar & tinggi lanskap dengan persen yang sama (genap, cap proporsional 3840×2160) sehingga rasio selalu sama dengan layar; batas minimum tidak seragam di `applyWindowOptions`/`RuntimeManager`/`GameScreen` dihapus (min 2 px) agar layar kecil pada 40% tidak terdistorsi. `GameLaunchPanel` memakai `fullscreenResolution`. **Fix tombol Create New World / Cancel tidak bisa ditekan**: zona transparan hotbar bawah-tengah di `TouchOverlay` kini punya parameter `hotbarTapEnabled`; `GameScreen` melacak `CallbackBridge.isCursorGrabbed()` tiap 200 ms dan hanya mengaktifkan zona itu saat in-game, sehingga di menu sentuhan lolos ke tombol GUI Minecraft. Cek statis kurung/string seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.66/77: **Kontrol sentuh hanya muncul di dalam game + langsung mulai tanpa menu Mainkan** - `GameScreen.kt` membungkus `TouchOverlay` dengan `if (inGame)` sehingga di menu/GUI Minecraft overlay kontrol (joystick, tombol, hotbar zone) tidak tampil dan sentuhan langsung diteruskan ke game; `pressedOverlayKeys` melacak key yang ditekan tombol overlay/kustom dan `LaunchedEffect(inGame)` melepas semua KEY_UP + mereset gerak joystick saat keluar dari mode in-game agar tidak ada key stuck. **Langsung main tanpa menu Mainkan**: `GameLaunchPanel` menerima parameter `directLaunch`; saat tombol PLAY/wizard selesai `MainActivity` mengaktifkannya sehingga panel hanya menampilkan indikator ringkas "Starting Minecraft…" (atau kartu error + Retry/Back bila gagal) dan otomatis memasang runtime/Mojang lalu membuka `GameScreen`; setelah keluar game `launchInstanceId` direset dan pengguna kembali ke daftar instance.

- 0.9.67/78: **Tombol klik kiri/kanan kembali + keluar inventory + hotbar asli + fullscreen tanpa celah + mitigasi keluar sendiri** - `OverlayFeature.ATTACK` dan `INTERACT` dikembalikan ke default visible/layout (Attack 0.43/0.52 66dp, Interact 0.84/0.62 72dp), ikon pedang/bidikan, label panel Kontrol, dan `GameScreen` memetakan keduanya ke `MOUSE_DOWN/MOUSE_UP` a=0/1; tombol mouse yang masih tertahan dilepas saat keluar in-game/GameScreen dilepas. `ControlPrefs` naik ke versi 6 (reset sekali). **Keluar inventory**: `GameScreen` melacak `enteredWorld` (true setelah kursor pernah di-grab); saat GUI/inventory terbuka setelah masuk dunia, overlay minimal berisi INVENTORY + PAUSE tetap tampil sehingga inventory bisa ditutup, sementara di menu utama tetap tersembunyi. **Hotbar asli**: `TouchOverlay` menerima `hotbarWidthFraction`/`hotbarHeightFraction` dari `GameScreen` (182 x 22 GUI px dikali GUI scale dari options.txt `guiScale` atau auto vanilla, dibagi ukuran jendela game), menempel di tepi bawah-tengah, dan memetakan ketukan `((x/size*182)-1)/20` ke slot 1..9 persis posisi slot asli. **Fullscreen tanpa celah hitam**: `Dialog` layar penuh dihapus — `GameScreen` dirender langsung di window Activity root dengan `decorFitsSystemWindows=false`, cutout `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS` (API 30+)/`SHORT_EDGES` (28-29), `FLAG_KEEP_SCREEN_ON`, dan `SOFT_INPUT_ADJUST_NOTHING` agar keyboard pencarian musik tidak mengubah ukuran permukaan game; nilai window dipulihkan saat keluar. **Mitigasi keluar sendiri**: manifest menambah `configChanges` (screenLayout/smallestScreenSize/keyboard/navigation/density/fontScale/layoutDirection/locale/touchscreen/mcc/mnc) + `resizeableActivity=false` agar Activity tidak dibuat ulang saat bermain; `LaunchProfileBuilder` memakai `-Xms` kecil (min(256MB, heap/4)) agar tidak mengunci separuh heap di RAM sejak awal (mengurangi risiko dibunuh LMK); crash report terakhir tetap ditulis ke `logs/axel-last-exit.txt`/`logs/axel-crash.txt`. Cek statis kurung/string seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.68/79: **Tombol Keyboard default yang tetap tampil di menu** - `OverlayFeature.KEYBOARD` ditambahkan di akhir enum, masuk `defaultVisible`, layout default `ControlButtonLayout(KEYBOARD, 0.37f, -0.85f, 52f)` (baris atas antara DEBUG 0.12 dan PERSPECTIVE 0.62), label "Keyboard" di `ControlPanel.featureLabel`, ikon keyboard Canvas di `TouchOverlay.OverlayIcon`; `TouchOverlay` menerima parameter `activeFeatures` untuk menyorot tombol yang aktif (Keyboard saat keyboard terbuka). `ControlPrefs` naik ke `LAYOUT_VERSION = FEATURES_VERSION = 7` (reset sekali agar KEYBOARD muncul). File baru `feature/launch/GameTextInputView.kt`: `EditText` tak terlihat (pola TouchCharInput Pojav) berisi filler 30 spasi; TextWatcher mengirim penghapusan sebagai Backspace GLFW 259 (KEY_DOWN + `TYPE_CHAR` '\\b' + KEY_UP) dan karakter baru sebagai `TYPE_CHAR` (UTF-16 code unit); Enter (IME action/tombol) mengirim Enter GLFW 257 lalu menutup keyboard; Back di `onKeyPreIme` hanya menutup keyboard; kehilangan fokus/window focus menutup keyboard. `NativeBridge.InputEvent.TYPE_CHAR = 9` dan `axel_bridge.cpp` `sendInput` `case 9` memanggil `critical_send_char_mods(ch, 0)` lalu `critical_send_char(ch)`. `GameScreen`: `keyboardActive` + `TextInputHolder` + `DisposableEffect` yang memanggil `disableInput()` saat dispose; `AndroidView` 1dp alpha 0 di pojok kiri-bawah; fitur menu = KEYBOARD (bila ada di `visibleFeatures`) + INVENTORY/PAUSE bila `enteredWorld`, jadi tombol Keyboard tetap tampil di menu utama maupun GUI; handler `OverlayFeature.KEYBOARD -> if (pressed) toggleInput()`. Hotbar tap tetap hanya in-game. Cek statis kurung/string (Kotlin 12 file + C++ brace/paren/bracket) seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.69/80: **Fix musik in-game (jeda sendiri + force close)** - `MusicPlayerController` memakai `AudioAttributes` media + `handleAudioFocus=false` + `handleAudioBecomingNoisy=false`, `DefaultLoadControl` lebih kecil (5000/15000/1500/3000, prioritize time, back buffer 0), state baru `isBuffering`, `playIntent`/`retryCount`/`retryJob` dan `handleFailure` yang me-resolve ulang URL lalu lanjut dari posisi terakhir (maks 3 retry, jeda 1,5 dtk x percobaan, reset saat STATE_READY; `toggle` berbasis `playIntent`, `resume`/`stop`/`pause`/`removeTrack`/`clearPlaylist`/`release` membersihkan intent/job/retry), volume disanitasi finite, error dicatat ke `logs/axel-music.log`. `GameScreen`: gesture kamera & tombol musik `awaitFirstDown(requireUnconsumed = true)`, panel musik diperluas menelan sisa sentuhan lewat `pointerInput` consume-all, posisi pill/volume/posisi disanitasi finite, indikator "Buffering…", ikon pause saat buffering, tombol Close menyembunyikan keyboard (`LocalSoftwareKeyboardController`). `TouchOverlay`: semua gesture (tombol, joystick/d-pad, kustom, editor) `requireUnconsumed = true` sehingga sentuhan yang dikonsumsi panel musik tidak bocor ke overlay/kamera. `ControlPrefs.loadMusicPillPosition` cek `isFinite()`. `AndroidManifest` `android:largeHeap="true"`. `AxelApplication.installCrashLogger` menulis uncaught exception Java ke `<storageRoot>/logs/axel-java-crash.txt` lalu meneruskan ke handler bawaan. `MainActivity` MusicPanel ikut menampilkan buffering + sanitasi nilai. Cek statis kurung/string seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.70/81: **Sistem multi-akun ala PrismLauncher/Pojav + fix skin tidak berubah** - `feature/account/AccountStore.kt` baru: `@Serializable AccountRecord` (id, type microsoft/elyby/offline, username, uuid, token, expiresAt, skinUrl, profileUpdatedAt; helper `toMicrosoft`/`toEly`/`resolvedSkinUrl`/`offlineUuid` deterministik OfflinePlayer:<nama>), `AccountStore` (prefs `axel_accounts` key `accounts` JSON array + `activeId`; migrasi sekali jalan dari `axel_ms_account`/`axel_ely_account`/`axel_player`; `upsert`/`remove`/`setActive`), dan `AccountManager.refreshAccount` (Microsoft: refresh bila kedaluwarsa atau `MicrosoftAuth.refreshProfile` bila masih berlaku dengan fallback refresh penuh; Ely.by: `ElyByAuth.refresh` best-effort; offline: bersihkan cache). `MicrosoftLoginDialog` ditulis ulang menjadi manajer akun: daftar akun (Use/Refresh skin/Remove, penanda Active), tambah Microsoft device code, Ely.by (2FA), dan offline tanpa menimpa akun lain. `MainActivity` memakai state `accounts`/`activeAccountId` + `skinRevision` (PlayerSkin `refreshKey`/`forceRefresh`), refresh akun aktif saat start, logout menghapus akun aktif terkait; `GameLaunchPanel` menambah `onElyAccountUpdated`, refresh token Ely.by sekali per peluncuran dan ambil ulang profil Microsoft sebelum meluncur (fallback akun lama bila non-kedaluwarsa gagal); `RuntimeManager` menormalkan UUID ke format 8-4-4-4-12 huruf kecil (`normalizeDashedUuid`) untuk `--uuid`/`auth_uuid`/`auth_session`. **Fix skin**: akar masalah avatar launcher selalu Steve adalah URL skin `http://` diblokir kebijakan cleartext (targetSdk 28) dan respons non-PNG ikut disimpan; `AccountSkinLoader` menaikkan `http://` ke `https://` untuk host resmi (minecraft.net/mojang.com/ely.by), unduh streaming `.part` + validasi tanda tangan PNG + conditional GET `If-Modified-Since` (304 memakai cache) + fallback cache + logcat tag `AxelSkin`; `res/xml/network_security_config.xml` (cleartext hanya host resmi) dipasang lewat `android:networkSecurityConfig` di manifest; `MicrosoftAuth.fetchProfile` memilih skin berstatus `ACTIVE` dan menaikkan URL ke https serta menambah `refreshProfile(account)`; ProGuard keep `AccountRecord`. Cek statis kurung/string seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.71/82: **Audit menyeluruh + perbaikan kecil akun/skin** - audit statis seluruh 46 file Kotlin/Java/C++ (keseimbangan kurung/string, 7 XML valid, manifest + network_security_config + resource, simbol JNI Kotlin<->C++ & konstanta InputEvent 1-9, env AXEL_*, import internal & paket, readBytes hanya metadata kecil, tidak ada runBlocking/TODO/sleep) dan perbaikan: (1) AccountSkinLoader.load tidak lagi memaksa skin bawaan Steve untuk pemain bernama "Steve" yang punya skinUrl atau akun Ely.by (syarat sekarang name kosong, atau nama Steve TANPA skinUrl dan bukan Ely.by); (2) AccountStore.loadAccounts menghapus penyimpanan akun lama (prefs axel_ms_account/axel_ely_account/axel_player) setelah migrasi sukses lewat clearLegacy agar token lama tidak tersimpan ganda / muncul lagi bila JSON rusak; (3) MainActivity menghapus import ElyAccountStore/MicrosoftAccountStore yang tak terpakai dan LaunchedEffect refresh akun aktif kini selalu menaikkan skinRevision walau field akun tidak berubah (cache skin sudah dibersihkan refreshAccount sehingga avatar tetap memuat ulang). Cek statis kurung/string seimbang; belum diuji di perangkat.

- 0.9.72/83: **Stabil saat bermain (tidak keluar sendiri)** - `GameScreen` menyambungkan ulang surface baru ke bridge native lewat `NativeBridge.updateSurface` -> JNI `nativeUpdateSurface` -> `JREUtils.setupBridgeWindow` (gaya Pojav di surfaceCreated) sehingga kembali dari background tidak mematikan jendela game; C++ menyimpan GlobalRef surface terbaru (`storeLatestSurface`/`borrowLatestSurface`/`clearLatestSurface`) dan `prepareLaunch` memakai surface terbaru agar Activity yang dibuat ulang saat JVM disiapkan tetap memakai permukaan hidup. Sesi game disimpan di `ActiveGameStore` (di luar state Compose) dan `GameScreen` mendeteksi JVM yang sudah berjalan (`isJvmUsed`/prefix status berjalan) lalu hanya menyambung ulang surface tanpa `startGame` kedua; manifest `MainActivity` memakai `launchMode="singleTask"` + `alwaysRetainTaskState="true"` agar membuka ikon launcher kembali ke game yang berjalan. `MemoryGuard` menurunkan batas aman heap ke 40% RAM fisik (rekomendasi 22%, maks 3072 MB, lantai minimum tidak melebihi cap) dan `RuntimeManager` membuang `-Xmx`/`-Xms` dari extra JVM args agar heap tervalidasi tidak tertimpa. Cek statis kurung/string seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.73/84: **JRE25 untuk MC 26.x + fix FC dialog login + musik hemat daya/cepat** - MC 26.1 (javaVersion 25) sebelumnya dipaksa ke JRE21 sehingga FC saat Play: kini PojavRuntimeInstaller.downloadAndInstallJre25 mengunduh jre25-pojav.zip MojoLauncher (rolling) dan menggabung split universal+bin-<arch> ke runtime/jre25; RuntimeManager mewajibkan JRE25 untuk requiredJava>21 (status, missing, buildLaunchSpec, warning FC eksplisit) dan GameLaunchPanel mengunduhnya otomatis/manual. Fix FC saat membuka dialog akun: MicrosoftLoginDialog membungkus Column scroll di Box berheightIn(max=360.dp) (AlertDialog mengukur isi dengan batas tak hingga -> IllegalStateException). Musik: MusicPlayerController kini LAZY (ExoPlayer hanya dibuat saat lagu pertama diputar; pause/seek/volume/polling memakai playerInstance dan tidak membuat player; polling tidur 2 dtk tanpa player), idle-release 5 menit setelah pause/stop, timeout HTTP 8/15 dtk; YtMusicRepository meng-cache hasil pencarian (10 mnt) & URL stream per videoId (30 mnt, di-invalidate controller saat retry). Cek statis kurung seimbang; belum dikompilasi/diuji di perangkat sampai CI hijau.

- 0.9.74/85: **Fix FC MC 1.21.11 (Java 21)** - panel Mainkan sebelumnya mengunduh JRE17 untuk versi Java 21 bila JRE21 bundel tidak terpasang (bundel hanya arm64 / ekstraksi parsial terkunci marker .bundel-pojav-v3) sehingga JVM menolak class Java 21 (FC saat Play). Kini: PojavRuntimeInstaller.downloadAndInstallJre21 (zip MojoLauncher jre21-pojav, extractor gabung universal+bin yang sama dengan JRE25), installBundledRuntime self-heal (marker hanya berlaku bila bridge+JRE8/17/21 lengkap), autoPrepare & tombol unduh memilih JRE berdasarkan requiredJava yang sebenarnya (8/17/21/25). Cek statis kurung seimbang; belum diuji di perangkat.

## 9. Alur Update di Folder Lokal

- Folder proyek lokal: `Documents/AxelLauncher` (di perangkat pengguna).
- Setiap update: ubah file di folder ini/workspace, samakan dengan folder lokal
  (salin/timpa atau via git), lalu build lewat Android Studio atau push ke GitHub
  untuk CI. Jangan menyimpan kredensial (token GitHub, keystore, dll.) di repo.
