// Jembatan native Axel (JNI) — mesin peluncur JVM Minecraft milik Axel.
//
// Mesin peluncur utama (MESIN AXEL) mengadopsi artefak bridge Pojav untuk
// rendering/input (libpojavexec.so, libgl4es_114.so, LWJGL Pojav,
// lwjgl-glfw-classes.jar), tetapi TIDAK memakai VMLauncher/JLI_Launch Pojav:
//   1) Di thread Java pemanggil (nativeStartGame): dlopen libpojavexec.so lalu
//      JNI_OnLoad(vm ART) untuk mendaftarkan input di kelas aplikasi
//      org.lwjgl.glfw.CallbackBridge (harus dari thread Java pemanggil).
//   2) Di thread game: pasang env + LD_LIBRARY_PATH, muat library inti JRE
//      (libjli, libjava, libverify) lalu libjvm.so, setupBridgeWindow(surface),
//      chdir(gameDir), lalu buat JVM langsung dengan JNI_CreateJavaVM memakai
//      opsi JVM dari Kotlin (java.class.path dari AXEL_CLASSPATH) dan panggil
//      mainClass.main(String[]) lewat JNI — tanpa lapisan java launcher.
//   3) GLFW sisi JRE memuat libpojavexec.so (System.loadLibrary("pojavexec") ->
//      JNI_OnLoad dengan vm JRE), menggambar lewat gl4es ke Surface Android;
//      input overlay dikirim lewat critical_send_* milik libpojavexec.
//
// Jalur cadangan: bila JNI_CreateJavaVM gagal atau AXEL_ENGINE=pojav, peluncuran
// memakai VMLauncher Pojav (Java_com_oracle_dalvik_VMLauncher_launchJVM /
// JLI_Launch) dengan semua .so JRE dimuat seperti Pojav aslinya. Bila
// libpojavexec.so tidak ada sama sekali, mesin Axel tetap membuat JVM + main
// tetapi layar tidak tergambar dan input tidak tersedia (status jujur).
//
// Bila ada yang kurang, status berisi "BELUM_TERSEDIA: ..." / "GAGAL: ..."
// apa adanya dan tidak pernah mengklaim game berjalan bila tidak.

#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <pthread.h>
#include <dirent.h>
#include <unistd.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <algorithm>
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <mutex>
#include <string>
#include <vector>

#define LOG_TAG "AxelBridge"
#define LOG_TAG_JVM "AxelJvm"
#define ALOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define ALOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define JLOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG_JVM, __VA_ARGS__)

namespace axel {

static std::mutex g_mu;
static std::string g_status = "Ready.";
static bool g_running = false;

static void setStatus(const std::string &s) {
    {
        std::lock_guard<std::mutex> lk(g_mu);
        g_status = s;
    }
    ALOGI("%s", s.c_str());
}

// Akhir peluncuran (SELESAI/GAGAL): status final + izinkan percobaan berikutnya.
static void finishRun(const std::string &s) {
    {
        std::lock_guard<std::mutex> lk(g_mu);
        g_status = s;
        g_running = false;
    }
    ALOGI("%s", s.c_str());
}

static std::string getStatus() {
    std::lock_guard<std::mutex> lk(g_mu);
    return g_status;
}

static std::string envValue(const std::vector<std::string> &env, const std::string &key) {
    std::string prefix = key + "=";
    for (auto &e : env) {
        if (e.rfind(prefix, 0) == 0) return e.substr(prefix.size());
    }
    return "";
}

static bool fileExists(const std::string &path) {
    struct stat st;
    return stat(path.c_str(), &st) == 0 && S_ISREG(st.st_mode);
}

static bool dirExists(const std::string &path) {
    struct stat st;
    return stat(path.c_str(), &st) == 0 && S_ISDIR(st.st_mode);
}

static std::vector<std::string> splitLines(const std::string &s) {
    std::vector<std::string> out;
    size_t start = 0;
    while (start <= s.size()) {
        size_t pos = s.find('\n', start);
        if (pos == std::string::npos) {
            if (start < s.size()) out.push_back(s.substr(start));
            break;
        }
        if (pos > start) out.push_back(s.substr(start, pos - start));
        start = pos + 1;
    }
    return out;
}

static std::string replaceAll(std::string s, const std::string &from, const std::string &to) {
    if (from.empty()) return s;
    size_t pos = 0;
    while ((pos = s.find(from, pos)) != std::string::npos) {
        s.replace(pos, from.size(), to);
        pos += to.size();
    }
    return s;
}

static int toInt(const std::string &s, int fallback) {
    if (s.empty()) return fallback;
    char *end = nullptr;
    long v = strtol(s.c_str(), &end, 10);
    if (end == s.c_str() || v <= 0 || v > 2147483647L) return fallback;
    return (int) v;
}

// Daftar file .so di satu folder (tidak rekursif).
static std::vector<std::string> listSoFiles(const std::string &dir) {
    std::vector<std::string> out;
    DIR *d = opendir(dir.c_str());
    if (!d) return out;
    struct dirent *ent;
    while ((ent = readdir(d)) != nullptr) {
        std::string name = ent->d_name;
        if (name.size() > 3 && name.rfind(".so", name.size() - 3) == name.size() - 3) {
            out.push_back(dir + "/" + name);
        }
    }
    closedir(d);
    return out;
}

// Daftar subfolder langsung di satu folder (mis. lib/aarch64, lib/arm, lib/amd64).
static std::vector<std::string> listSubDirs(const std::string &dir) {
    std::vector<std::string> out;
    DIR *d = opendir(dir.c_str());
    if (!d) return out;
    struct dirent *ent;
    while ((ent = readdir(d)) != nullptr) {
        std::string name = ent->d_name;
        if (name == "." || name == "..") continue;
        std::string full = dir + "/" + name;
        if (dirExists(full)) out.push_back(full);
    }
    closedir(d);
    return out;
}

// ── libpojavexec.so: sidik fungsi yang dipakai ────────────────────────────────

struct PojavLib {
    void *handle = nullptr;
    bool attempted = false;
    std::string error;      // empty = ready; "none" = not installed
    jint (*jniOnLoad)(JavaVM *, void *) = nullptr;
    jint (*launchJvm)(JNIEnv *, jclass, jobjectArray) = nullptr;
    void (*setupBridgeWindow)(JNIEnv *, jclass, jobject) = nullptr;
    void (*releaseBridgeWindow)(JNIEnv *, jclass) = nullptr;
    void (*setLdLibraryPath)(JNIEnv *, jclass, jstring) = nullptr;
    // Exit trap Pojav: nominal_exit (dipanggil launchJVM saat SIGABRT/exit)
    // memakai exitTrap_jvm/ExitActivity yang diisi setupExitMethod.
    void (*setupExitMethod)(JNIEnv *, jclass, jobject) = nullptr;
    bool exitTrapReady = false;
    // Exit hook Pojav (libbytehook.so + libexithook.so -> initializeHooks).
    void *exitHookHandle = nullptr;
    void (*initializeHooks)(JNIEnv *, jclass) = nullptr;
    bool hooksInstalled = false;
    bool vmStarted = false;
};

static PojavLib g_pojav;
static std::mutex g_pojavMu;
static JavaVM *g_artVm = nullptr;

// Surface terbaru (GlobalRef) agar prepareLaunch memakai permukaan yang
// masih hidup bila Activity dibuat ulang saat JVM belum selesai disiapkan.
static std::mutex g_surfaceMu;
static jobject g_latestSurface = nullptr;

// ── Input: pointer fungsi critical_* dari libpojavexec.so ────────────────────
// Fungsi-fungsi ini dipanggil langsung dari C++ (tanpa lewat ART) dan membaca
// state pojav_environ di dalam libpojavexec.so yang sama.

struct InputLib {
    void *handle = nullptr;
    void (*setInputReady)(jboolean) = nullptr;
    jboolean (*sendChar)(jchar) = nullptr;
    jboolean (*sendCharMods)(jchar, jint) = nullptr;
    void (*sendKey)(jint, jint, jint, jint) = nullptr;
    void (*sendCursorPos)(jfloat, jfloat) = nullptr;
    void (*sendMouseButton)(jint, jint, jint) = nullptr;
    void (*sendScroll)(jdouble, jdouble) = nullptr;
    void (*sendScreenSize)(jint, jint) = nullptr;
    bool screenSizeSent = false;
    int winW = 1280;
    int winH = 720;
};

static InputLib g_input;

// Konstanta GLFW (sama dengan glfw3.h).
static const int GLFW_PRESS = 1;
static const int GLFW_RELEASE = 0;
static const int GLFW_MOUSE_BUTTON_LEFT = 0;

// ── Alihkan stdout/stderr JVM ke logcat (tag AxelJvm) + file log ─────────────

struct JvmLogPipe {
    int readFd;
    int fileFd;   // -1 bila file log tidak bisa dibuat
};

// Satu thread membaca pipa stdout/stderr JVM: diteruskan ke logcat (tag AxelJvm)
// dan ditulis ke <gameDir>/logs/axel-jvm.log.
// Muat satu library native dengan path penuh secara GLOBAL (seperti
// JREUtils.dlopen milik Pojav). Dipakai untuk preload renderer/OpenAL/hook
// sebelum JVM dibuat; gagal tidak menghentikan peluncuran (dicatat di logcat).
static void preloadGlobal(const std::string &path) {
    if (!fileExists(path)) {
        ALOGI("preload skipped (not found): %s", path.c_str());
        return;
    }
    void *h = dlopen(path.c_str(), RTLD_LAZY | RTLD_GLOBAL);
    if (!h) {
        const char *e = dlerror();
        ALOGE("preload %s failed: %s", path.c_str(), e ? e : "?");
    }
}

static void *jvmLogThread(void *arg) {
    JvmLogPipe *p = (JvmLogPipe *) arg;
    char buf[2048];
    while (true) {
        ssize_t n = read(p->readFd, buf, sizeof(buf) - 1);
        if (n <= 0) break;
        if (p->fileFd >= 0) {
            ssize_t w = write(p->fileFd, buf, (size_t) n);
            (void) w;
        }
        buf[n] = '\0';
        // Buang newline di ujung supaya satu baris = satu entri logcat.
        while (n > 0 && (buf[n - 1] == '\n' || buf[n - 1] == '\r')) buf[--n] = '\0';
        if (n > 0) JLOGI("%s", buf);
    }
    if (p->fileFd >= 0) close(p->fileFd);
    close(p->readFd);
    delete p;
    return nullptr;
}

// Tulis laporan crash untuk SEMUA kegagalan peluncuran (termasuk saat JVM
// berhenti dengan kode != 0 tanpa lewat exit hook Pojav). Berisi alasan + ekor
// log stdout/stderr JVM agar bisa dibaca/disalin dari panel Mainkan.
static void writeCrashReport(const std::string &gameDir, const std::string &reason) {
    if (gameDir.empty()) return;
    std::string logDir = gameDir + "/logs";
    mkdir(logDir.c_str(), 0777);
    usleep(150000); // beri kesempatan jvmLogThread menyalin sisa pipe ke file
    FILE *f = fopen((logDir + "/axel-crash.txt").c_str(), "w");
    if (!f) return;
    time_t now = time(nullptr);
    struct tm tmv;
    char stamp[64] = "unknown";
    if (localtime_r(&now, &tmv)) strftime(stamp, sizeof(stamp), "%Y-%m-%d %H:%M:%S", &tmv);
    fprintf(f, "=== Axel crash report ===\n");
    fprintf(f, "time: %s\n", stamp);
    fprintf(f, "reason: %s\n", reason.c_str());
    std::string jvmLogPath = logDir + "/axel-jvm.log";
    FILE *in = fopen(jvmLogPath.c_str(), "rb");
    if (in) {
        fseek(in, 0, SEEK_END);
        long len = ftell(in);
        if (len < 0) len = 0;
        long start = len > 12000 ? len - 12000 : 0;
        fseek(in, start, SEEK_SET);
        fprintf(f, "--- tail of JVM output (%s) ---\n", jvmLogPath.c_str());
        char buf[4096];
        size_t n;
        while ((n = fread(buf, 1, sizeof(buf), in)) > 0) fwrite(buf, 1, n, f);
        fclose(in);
        if (len == 0 || start > 0) fprintf(f, "\n");
    } else {
        fprintf(f, "jvm log: not found (%s)\n", jvmLogPath.c_str());
    }
    fclose(f);
    ALOGE("Crash report written: %s/logs/axel-crash.txt (%s)", gameDir.c_str(), reason.c_str());
}

static void redirectJvmOutput(const std::string &gameDir) {
    int logFd = -1;
    if (!gameDir.empty()) {
        std::string logDir = gameDir + "/logs";
        mkdir(logDir.c_str(), 0777);
        logFd = open((logDir + "/axel-jvm.log").c_str(), O_WRONLY | O_CREAT | O_TRUNC, 0666);
    }
    int pfd[2];
    if (pipe(pfd) != 0) {
        if (logFd >= 0) close(logFd);
        return;
    }
    dup2(pfd[1], STDOUT_FILENO);
    dup2(pfd[1], STDERR_FILENO);
    close(pfd[1]);
    JvmLogPipe *p = new JvmLogPipe{pfd[0], logFd};
    pthread_t t;
    if (pthread_create(&t, nullptr, jvmLogThread, p) == 0) {
        pthread_detach(t);
    } else {
        delete p;
        if (logFd >= 0) close(logFd);
        close(pfd[0]);
    }
    setvbuf(stdout, nullptr, _IOLBF, 0);
}

static std::string ensurePojavRegistered(JNIEnv *env, const std::string &libDir) {
    std::lock_guard<std::mutex> lk(g_pojavMu);
    if (g_pojav.attempted) {
        if (g_pojav.handle) return "";
        // Kegagalan sebelumnya tidak boleh mengunci selamanya: beri kesempatan
        // mencoba lagi setelah pengguna memperbaiki file bridge di disk.
        g_pojav.attempted = false;
    }
    g_pojav.attempted = true;

    std::string execPath = libDir + "/libpojavexec.so";
    if (!fileExists(execPath)) {
        g_pojav.error = "none";
        return g_pojav.error;
    }
    if (env->GetJavaVM(&g_artVm) != JNI_OK || !g_artVm) {
        g_pojav.error = "ART JavaVM could not be read from the calling thread";
        return g_pojav.error;
    }
    void *h = dlopen(execPath.c_str(), RTLD_NOW | RTLD_GLOBAL);
    if (!h) {
        const char *err = dlerror();
        g_pojav.error = std::string("dlopen libpojavexec.so failed: ") + (err ? err : "?");
        return g_pojav.error;
    }
    auto onLoad = (jint (*)(JavaVM *, void *)) dlsym(h, "JNI_OnLoad");
    auto launch = (jint (*)(JNIEnv *, jclass, jobjectArray)) dlsym(h, "Java_com_oracle_dalvik_VMLauncher_launchJVM");
    if (!onLoad || !launch) {
        g_pojav.error = "libpojavexec.so does not export JNI_OnLoad / launchJVM (incompatible Pojav APK)";
        return g_pojav.error;
    }
    // Wajib dari thread Java pemanggil: FindClass("org/lwjgl/glfw/CallbackBridge")
    // di dalam JNI_OnLoad memakai class loader aplikasi Axel.
    jint ver = onLoad(g_artVm, nullptr);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        g_pojav.error = "JNI_OnLoad libpojavexec threw an exception — org.lwjgl.glfw.CallbackBridge class mismatch";
        return g_pojav.error;
    }
    if (ver < 0) {
        g_pojav.error = "JNI_OnLoad libpojavexec rejected (code " + std::to_string((int) ver) + ")";
        return g_pojav.error;
    }
    g_pojav.handle = h;
    g_pojav.jniOnLoad = onLoad;
    g_pojav.launchJvm = launch;
    g_pojav.setupBridgeWindow = (void (*)(JNIEnv *, jclass, jobject))
        dlsym(h, "Java_net_kdt_pojavlaunch_utils_JREUtils_setupBridgeWindow");
    g_pojav.releaseBridgeWindow = (void (*)(JNIEnv *, jclass))
        dlsym(h, "Java_net_kdt_pojavlaunch_utils_JREUtils_releaseBridgeWindow");
    g_pojav.setLdLibraryPath = (void (*)(JNIEnv *, jclass, jstring))
        dlsym(h, "Java_net_kdt_pojavlaunch_utils_JREUtils_setLdLibraryPath");
    g_pojav.setupExitMethod = (void (*)(JNIEnv *, jclass, jobject))
        dlsym(h, "Java_net_kdt_pojavlaunch_utils_JREUtils_setupExitMethod");

    // Exit trap Pojav WAJIB dipasang sebelum JVM: launchJVM memasang handler
    // SIGABRT yang memanggil nominal_exit(), dan nominal_exit me-dereference
    // exitTrap_jvm tanpa cek NULL. Tanpa setupExitMethod, setiap abort/exit
    // JVM berubah menjadi SIGSEGV (aplikasi force close). Dipanggil di thread
    // Java pemanggil ini agar FindClass("net/kdt/pojavlaunch/ExitActivity")
    // memakai class loader aplikasi Axel.
    if (g_pojav.setupExitMethod && !g_pojav.exitTrapReady) {
        jclass exitCls = env->FindClass("net/kdt/pojavlaunch/ExitActivity");
        if (exitCls) {
            jmethodID getCtx = env->GetStaticMethodID(exitCls, "getAppContext", "()Landroid/content/Context;");
            if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); getCtx = nullptr; }
            jobject ctx = getCtx ? env->CallStaticObjectMethod(exitCls, getCtx) : nullptr;
            if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); ctx = nullptr; }
            if (ctx) {
                g_pojav.setupExitMethod(env, nullptr, ctx);
                if (env->ExceptionCheck()) {
                    env->ExceptionDescribe();
                    env->ExceptionClear();
                    ALOGE("setupExitMethod threw an exception — Pojav exit trap not installed");
                } else {
                    g_pojav.exitTrapReady = true;
                    ALOGI("Pojav exit trap installed (setupExitMethod)");
                }
                env->DeleteLocalRef(ctx);
            } else {
                ALOGE("ExitActivity.getAppContext() is null — Pojav exit trap not installed");
            }
            env->DeleteLocalRef(exitCls);
        } else {
            env->ExceptionClear();
            ALOGE("class net.kdt.pojavlaunch.ExitActivity not found — Pojav exit trap not installed");
        }
    }

    // Pointer input (critical_* adalah fungsi global non-static di input_bridge_v3.c).
    g_input.handle = h;
    g_input.setInputReady = (void (*)(jboolean)) dlsym(h, "JavaCritical_org_lwjgl_glfw_CallbackBridge_nativeSetInputReady");
    g_input.sendChar = (jboolean (*)(jchar)) dlsym(h, "critical_send_char");
    g_input.sendCharMods = (jboolean (*)(jchar, jint)) dlsym(h, "critical_send_char_mods");
    g_input.sendKey = (void (*)(jint, jint, jint, jint)) dlsym(h, "critical_send_key");
    g_input.sendCursorPos = (void (*)(jfloat, jfloat)) dlsym(h, "critical_send_cursor_pos");
    g_input.sendMouseButton = (void (*)(jint, jint, jint)) dlsym(h, "critical_send_mouse_button");
    g_input.sendScroll = (void (*)(jdouble, jdouble)) dlsym(h, "critical_send_scroll");
    g_input.sendScreenSize = (void (*)(jint, jint)) dlsym(h, "critical_send_screen_size");
    g_input.screenSizeSent = false;
    ALOGI("libpojavexec.so siap (JNI_OnLoad ART -> %d, input=%s)",
          (int) ver, g_input.sendKey ? "present" : "missing");
    g_pojav.error.clear();
    return "";
}

// Pasang exit hook Pojav (sama seperti JREUtils.initializeHooks):
// libexithook.so menangkap exit() lewat bytehook dan memanggil nominal_exit,
// yang meneruskan kode keluar ke ExitActivity.showExitMessage (stub Axel)
// lalu System.exit(0) — bukan crash. libexithook.so NEEDED libbytehook.so +
// libpojavexec.so, jadi bytehook dimuat dulu dengan path penuh (soname-nya
// sama dengan nama NEEDED sehingga bionic memakai library yang sudah termuat).
static void installExitHooks(JNIEnv *artEnv, const std::string &libDir) {
    if (g_pojav.hooksInstalled || !artEnv) return;
    std::string bytehook = libDir + "/libbytehook.so";
    if (fileExists(bytehook)) {
        void *bh = dlopen(bytehook.c_str(), RTLD_NOW | RTLD_GLOBAL);
        if (!bh) {
            const char *e = dlerror();
            ALOGE("dlopen libbytehook.so failed: %s", e ? e : "?");
        }
    } else {
        ALOGI("libbytehook.so not found in %s — exit hook skipped", libDir.c_str());
        return;
    }
    std::string exithook = libDir + "/libexithook.so";
    if (!fileExists(exithook)) {
        ALOGI("libexithook.so not found in %s — exit hook skipped", libDir.c_str());
        return;
    }
    void *eh = dlopen(exithook.c_str(), RTLD_NOW | RTLD_GLOBAL);
    if (!eh) {
        const char *e = dlerror();
        ALOGE("dlopen libexithook.so failed: %s", e ? e : "?");
        return;
    }
    auto initHooks = (void (*)(JNIEnv *, jclass))
        dlsym(eh, "Java_net_kdt_pojavlaunch_utils_JREUtils_initializeHooks");
    if (!initHooks) {
        ALOGE("initializeHooks symbol not found in libexithook.so");
        return;
    }
    initHooks(artEnv, nullptr);
    if (artEnv->ExceptionCheck()) {
        artEnv->ExceptionDescribe();
        artEnv->ExceptionClear();
        ALOGE("initializeHooks threw an exception — exit hook inactive");
        return;
    }
    g_pojav.exitHookHandle = eh;
    g_pojav.initializeHooks = initHooks;
    g_pojav.hooksInstalled = true;
    ALOGI("Pojav exit hook installed (bytehook + exithook)");
}

// ── Input dari overlay sentuh ────────────────────────────────────────────────

static void sendInput(int eventType, float a, float b, float c) {
    (void) c;
    InputLib *in = &g_input;
    if (!in->handle) {
        ALOGI("input ignored (libpojavexec not loaded yet) event=%d", eventType);
        return;
    }
    if (!in->screenSizeSent && in->sendScreenSize) {
        in->sendScreenSize(in->winW, in->winH);
        in->screenSizeSent = true;
    }
    switch (eventType) {
        case 1: // KEY_DOWN
        case 2: { // KEY_UP
            int key = (int) a;
            int action = (eventType == 1) ? GLFW_PRESS : GLFW_RELEASE;
            if (in->sendKey) in->sendKey(key, 0, action, 0);
            // Tombol yang bisa diketik (mis. untuk chat) juga mengirim event char.
            if (eventType == 1 && in->sendChar && key >= 32 && key <= 126) {
                in->sendChar((jchar) key);
            }
            break;
        }
        case 3: { // TOUCH_MOVE: posisi kursor (0..1) -> piksel jendela GLFW
            if (in->sendCursorPos) {
                in->sendCursorPos(a * (float) in->winW, b * (float) in->winH);
            }
            break;
        }
        case 4: { // TOUCH_DOWN: posisi kursor + tombol kiri ditekan
            if (in->sendCursorPos) {
                in->sendCursorPos(a * (float) in->winW, b * (float) in->winH);
            }
            if (in->sendMouseButton) in->sendMouseButton(GLFW_MOUSE_BUTTON_LEFT, GLFW_PRESS, 0);
            break;
        }
        case 5: // TOUCH_UP: tombol kiri dilepas
            if (in->sendMouseButton) in->sendMouseButton(GLFW_MOUSE_BUTTON_LEFT, GLFW_RELEASE, 0);
            break;
        case 6: // SCROLL: a = xoffset, b = yoffset
            if (in->sendScroll) in->sendScroll((jdouble) a, (jdouble) b);
            break;
        case 7: // MOUSE_DOWN: a = tombol (0 kiri, 1 kanan)
            if (in->sendMouseButton) in->sendMouseButton((jint) a, GLFW_PRESS, 0);
            break;
        case 8: // MOUSE_UP: a = tombol (0 kiri, 1 kanan)
            if (in->sendMouseButton) in->sendMouseButton((jint) a, GLFW_RELEASE, 0);
            break;
        case 9: { // TYPE_CHAR: a = UTF-16 code unit dari keyboard virtual Android
            jchar ch = (jchar) ((int) a);
            if (in->sendCharMods) in->sendCharMods(ch, 0);
            if (in->sendChar) in->sendChar(ch);
            break;
        }
        default:
            break;
    }
}

// ── Pekerjaan peluncuran ─────────────────────────────────────────────────────

struct LaunchJob {
    std::string runtimeRoot;
    std::string jvmLib;
    std::string jvmHome;
    std::string libDir;
    std::string classpath;
    std::string mainClass;
    std::string gameArgs;      // dipisah '\n'
    std::string gameDir;
    std::vector<std::string> jvmArgs;
    std::vector<std::string> envVec;   // "KEY=VALUE" dari Kotlin
    jobject surface;           // GlobalRef; boleh null
};

// Penjaga "JVM hanya sekali per proses": berlaku untuk mesin Axel maupun Pojav.
static bool g_vmCreated = false;
static bool g_outputRedirected = false;

// Semua env non-AXEL_ dari Kotlin dipasang ke proses sebelum JVM dibuat.
static void applyEnv(const std::vector<std::string> &envVec) {
    for (auto &e : envVec) {
        size_t eq = e.find('=');
        if (eq == std::string::npos || eq == 0) continue;
        std::string key = e.substr(0, eq);
        if (key.rfind("AXEL_", 0) == 0) continue;
        setenv(key.c_str(), e.substr(eq + 1).c_str(), 1);
    }
}

static std::string getEnvString(const char *key) {
    const char *v = getenv(key);
    return v ? std::string(v) : std::string();
}

// Nama dasar file (tanpa folder) untuk penilaian prioritas pemuatan.
static std::string baseName(const std::string &path) {
    size_t slash = path.rfind('/');
    return slash == std::string::npos ? path : path.substr(slash + 1);
}

// Prioritas library inti JRE. Urutan ini penting karena ELF DT_NEEDED polos
// (tanpa RPATH/$ORIGIN) hanya bisa diresolusi Android linker bila library
// yang dibutuhkan sudah termuat di namespace proses. Contoh JRE8:
// libjvm <- libverify <- libjava <- libnet <- libnio (libnio.so butuh
// libnet.so; tanpa libnet preload, System.loadLibrary("nio") di JVM gagal
// dengan 'library "libnet.so" not found in namespace ...').
static int jreLibRank(const std::string &path) {
    static const char *priority[] = {
        "libjli.so", "libjvm.so", "libverify.so", "libjava.so",
        "libzip.so", "libnet.so", "libnio.so", "libmanagement.so",
        "libinstrument.so", "libjsig.so",
    };
    std::string base = baseName(path);
    for (int i = 0; i < (int) (sizeof(priority) / sizeof(priority[0])); ++i) {
        if (base == priority[i]) return i;
    }
    return 1000;
}

// Muat daftar .so JRE secara berurutan dan berulang: satu putaran bisa gagal
// untuk library yang dependensinya belum termuat (urutan readdir acak), jadi
// library yang gagal dicoba lagi pada putaran berikutnya selama ada kemajuan.
static void loadJreLibsOrdered(const std::vector<std::string> &paths, const char *tag) {
    std::vector<std::string> pending;
    for (auto &p : paths) {
        if (!fileExists(p)) continue;
        bool dup = false;
        for (auto &q : pending) {
            if (q == p) { dup = true; break; }
        }
        if (!dup) pending.push_back(p);
    }
    std::sort(pending.begin(), pending.end(), [](const std::string &a, const std::string &b) {
        int ra = jreLibRank(a), rb = jreLibRank(b);
        if (ra != rb) return ra < rb;
        return a < b;
    });
    std::vector<std::string> lastErrors;
    int loaded = 0;
    for (int pass = 0; pass < 8 && !pending.empty(); ++pass) {
        std::vector<std::string> failed;
        std::vector<std::string> errors;
        bool progress = false;
        for (auto &p : pending) {
            void *h = dlopen(p.c_str(), RTLD_LAZY | RTLD_GLOBAL);
            if (h) {
                progress = true;
                loaded++;
            } else {
                const char *e = dlerror();
                failed.push_back(p);
                errors.push_back(e ? e : "?");
            }
        }
        pending = failed;
        lastErrors = errors;
        if (!progress) break;
    }
    if (pending.empty()) {
        ALOGI("%s: %d library JRE dimuat", tag, loaded);
    } else {
        for (size_t i = 0; i < pending.size(); ++i) {
            ALOGE("%s: dlopen %s gagal: %s", tag, pending[i].c_str(),
                  i < lastErrors.size() ? lastErrors[i].c_str() : "?");
        }
    }
}

// Muat semua .so JRE (lib, lib/server, lib/jli, lib/<arch>/...) untuk jalur
// cadangan VMLauncher Pojav dengan urutan dependensi yang aman.
static void loadJreNativeLibs(const std::string &jvmHome, const std::string &jvmLib) {
    std::vector<std::string> candidates;
    candidates.push_back(jvmHome + "/lib/jli/libjli.so");
    candidates.push_back(jvmHome + "/lib/libjli.so");
    candidates.push_back(jvmLib);
    for (auto &p : listSoFiles(jvmHome + "/lib")) candidates.push_back(p);
    for (auto &p : listSoFiles(jvmHome + "/lib/server")) candidates.push_back(p);
    for (auto &p : listSoFiles(jvmHome + "/lib/jli")) candidates.push_back(p);
    // Pojav JRE baru (mis. JRE8/JRE21): native per-arsitektur di lib/<arch>/,
    // libjli di lib/<arch>/jli, libjvm di lib/<arch>/server.
    for (auto &sub : listSubDirs(jvmHome + "/lib")) {
        for (auto &p : listSoFiles(sub)) candidates.push_back(p);
        for (auto &p : listSoFiles(sub + "/jli")) candidates.push_back(p);
        for (auto &p : listSoFiles(sub + "/server")) candidates.push_back(p);
    }
    loadJreLibsOrdered(candidates, "JRE");
}

// Pemuat minimal untuk mesin Axel: library inti JRE yang dibutuhkan JVM dan
// System.loadLibrary dasar (java/nio/net/zip) dalam urutan dependensi ELF;
// tidak memuat libawt/libunpack/libfontmanager yang belum perlu.
static void *loadMinimalJreLibs(const std::string &jvmHome, const std::string &jvmLib, std::string &err) {
    auto tryLoad = [](const std::string &path, int flags) -> void * {
        if (!fileExists(path)) return nullptr;
        void *h = dlopen(path.c_str(), flags);
        if (!h) {
            const char *e = dlerror();
            ALOGI("dlopen %s -> failed: %s", path.c_str(), e ? e : "?");
        }
        return h;
    };
    std::string jvmDir = jvmHome + "/lib";
    {
        size_t slash = jvmLib.rfind('/');
        if (slash != std::string::npos) jvmDir = jvmLib.substr(0, slash);
    }
    std::vector<std::string> dirs = {
        jvmDir, jvmHome + "/lib", jvmHome + "/lib/jli", jvmHome + "/lib/server",
    };
    for (auto &sub : listSubDirs(jvmHome + "/lib")) {
        dirs.push_back(sub);
        dirs.push_back(sub + "/jli");
        dirs.push_back(sub + "/server");
    }
    auto findLib = [&](const char *nm) -> std::string {
        for (auto &d : dirs) {
            std::string p = d + "/" + nm;
            if (fileExists(p)) return p;
        }
        return "";
    };
    // libjli -> libjvm -> libverify -> libjava -> libnet -> libnio -> libzip.
    std::string jli = findLib("libjli.so");
    if (!jli.empty()) tryLoad(jli, RTLD_LAZY | RTLD_GLOBAL);
    void *lib = tryLoad(jvmLib, RTLD_NOW | RTLD_GLOBAL);
    if (!lib) lib = tryLoad(jvmLib, RTLD_LAZY | RTLD_GLOBAL);
    if (!lib) {
        const char *e = dlerror();
        err = std::string("dlopen libjvm.so failed: ") + (e ? e : "?");
        return nullptr;
    }
    const char *coreLibs[] = {
        "libverify.so", "libjava.so", "libnet.so", "libnio.so", "libzip.so",
    };
    for (auto &nm : coreLibs) {
        std::string p = findLib(nm);
        if (!p.empty()) tryLoad(p, RTLD_LAZY | RTLD_GLOBAL);
    }
    return lib;
}

// ── Thread game ─────────────────────────────────────────────────────────────

struct ArtThread {
    JavaVM *vm = nullptr;
    JNIEnv *env = nullptr;
    bool attached = false;
};

static bool attachArt(ArtThread &art) {
    art.vm = g_artVm;
    art.env = nullptr;
    art.attached = false;
    if (!art.vm) return false;
    void *tmp = nullptr;
    if (art.vm->GetEnv(&tmp, JNI_VERSION_1_6) == JNI_OK && tmp) {
        art.env = (JNIEnv *) tmp;
        return true;
    }
    if (art.vm->AttachCurrentThread(&art.env, nullptr) != JNI_OK || !art.env) {
        art.env = nullptr;
        return false;
    }
    art.attached = true;
    return true;
}

static void detachArt(ArtThread &art) {
    if (art.attached && art.vm) art.vm->DetachCurrentThread();
    art.attached = false;
}

// Lepas hanya GlobalRef surface (tanpa releaseBridgeWindow) untuk kegagalan
// sebelum bridge sempat terpasang.
// Simpan GlobalRef surface terbaru dan lepaskan ref lama (dipanggil dari
// thread ART yang memanggil JNI).
static void storeLatestSurface(JNIEnv *env, jobject surface) {
    if (!env) return;
    jobject ref = surface ? env->NewGlobalRef(surface) : nullptr;
    jobject old = nullptr;
    {
        std::lock_guard<std::mutex> lk(g_surfaceMu);
        old = g_latestSurface;
        g_latestSurface = ref;
    }
    if (old) env->DeleteGlobalRef(old);
}

// Ambil surface terbaru sebagai local ref untuk thread pemanggil; null bila
// belum ada.
static jobject borrowLatestSurface(JNIEnv *env) {
    if (!env) return nullptr;
    std::lock_guard<std::mutex> lk(g_surfaceMu);
    return g_latestSurface ? env->NewLocalRef(g_latestSurface) : nullptr;
}

static void clearLatestSurface(JNIEnv *env) {
    if (!env) return;
    jobject old = nullptr;
    {
        std::lock_guard<std::mutex> lk(g_surfaceMu);
        old = g_latestSurface;
        g_latestSurface = nullptr;
    }
    if (old) env->DeleteGlobalRef(old);
}

// Sambungkan ulang surface Android ke pojav_environ->pojavWindow (Pojav:
// setupBridgeWindow dipanggil lagi di surfaceCreated saat surface dibuat ulang).
static void updateBridgeSurface(JNIEnv *env, jobject surface) {
    if (!env || !surface) return;
    storeLatestSurface(env, surface);
    void (*setupWin)(JNIEnv *, jclass, jobject) = nullptr;
    {
        std::lock_guard<std::mutex> lk(g_pojavMu);
        setupWin = g_pojav.setupBridgeWindow;
    }
    if (!setupWin) {
        ALOGI("surface stored; Pojav bridge not registered yet");
        return;
    }
    setupWin(env, nullptr, surface);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        ALOGE("setupBridgeWindow threw an exception while re-attaching surface");
    } else {
        ALOGI("Native surface re-attached to Pojav bridge");
    }
}

static void releaseSurfaceRef(LaunchJob *job, JNIEnv *artEnv) {
    if (job->surface && artEnv) {
        artEnv->DeleteGlobalRef(job->surface);
        job->surface = nullptr;
    }
}

// Lepas surface bridge & GlobalRef setelah JVM berhenti (hindari bocor memori).
static void cleanupLaunch(LaunchJob *job, JNIEnv *artEnv) {
    if (!artEnv) return;
    if (g_pojav.releaseBridgeWindow) {
        g_pojav.releaseBridgeWindow(artEnv, nullptr);
        if (artEnv->ExceptionCheck()) artEnv->ExceptionClear();
    }
    if (job->surface) {
        artEnv->DeleteGlobalRef(job->surface);
        job->surface = nullptr;
    }
    clearLatestSurface(artEnv);
}

// Siapkan environment + LD_LIBRARY_PATH + bridge window + chdir untuk peluncuran.
// [minimalLibs] true = mesin Axel (hanya lib inti JRE), false = Pojav (semua .so).
static bool prepareLaunch(LaunchJob *job, JNIEnv *artEnv, bool minimalLibs, std::string &err) {
    applyEnv(job->envVec);

    std::string ldPath = getEnvString("LD_LIBRARY_PATH");
    std::string jvmDir = job->jvmHome + "/lib";
    {
        size_t slash = job->jvmLib.rfind('/');
        if (slash != std::string::npos) jvmDir = job->jvmLib.substr(0, slash);
    }
    if (ldPath.empty()) {
        ldPath = job->jvmHome + "/lib/jli:" + job->jvmHome + "/lib:" +
                 "/system/lib64:/vendor/lib64:/vendor/lib64/hw:" + job->libDir;
    }
    std::string fullLd = jvmDir + ":" + job->jvmHome + "/lib:" + job->libDir + ":" + ldPath;
    setenv("LD_LIBRARY_PATH", fullLd.c_str(), 1);
    if (g_pojav.setLdLibraryPath) {
        jstring jld = artEnv->NewStringUTF(fullLd.c_str());
        g_pojav.setLdLibraryPath(artEnv, nullptr, jld);
        artEnv->DeleteLocalRef(jld);
        if (artEnv->ExceptionCheck()) {
            artEnv->ExceptionDescribe();
            artEnv->ExceptionClear();
        }
    }

    // Preload library renderer GLOBAL sebelum JVM (seperti JREUtils.loadGraphicsLibrary
    // milik Pojav): LWJGL/GLFW memuat simbol GL4ES/OSMesa dari library ini.
    {
        std::string renderer = getEnvString("POJAV_RENDERER");
        std::string glLib = (renderer == "vulkan" || renderer == "vulkan_zink")
            ? "libOSMesa.so" : "libgl4es_114.so";
        if (!fileExists(job->libDir + "/" + glLib)) glLib = "libgl4es_114.so";
        preloadGlobal(job->libDir + "/" + glLib);
    }
    // libfreetype dari bridge Pojav (soname sama dengan kebutuhan libfontmanager JRE).
    preloadGlobal(job->libDir + "/libfreetype.so");

    if (minimalLibs) {
        setStatus("LOADING_JVM: " + job->jvmHome + " (JRE core, Axel engine)");
        std::string lerr;
        if (!loadMinimalJreLibs(job->jvmHome, job->jvmLib, lerr)) {
            err = lerr;
            return false;
        }
    } else {
        setStatus("LOADING_JVM: " + job->jvmHome + " (libjli + libjvm, Pojav path)");
        loadJreNativeLibs(job->jvmHome, job->jvmLib);
        // Urutan initJavaRuntime Pojav: libopenal.so setelah library JRE.
        preloadGlobal(job->libDir + "/libopenal.so");
        // Exit hook Pojav: tangkap exit()/SIGABRT -> nominal_exit -> ExitActivity,
        // bukan process crash tanpa penjelasan.
        installExitHooks(artEnv, job->libDir);
    }

    // Ukuran jendela awal ke pojav_environ (aman sebelum JVM; Pojav memanggil
    // CallbackBridge.sendScreenSize di refreshSize sebelum launchJavaVM).
    if (g_input.sendScreenSize) {
        g_input.sendScreenSize(g_input.winW, g_input.winH);
        g_input.screenSizeSent = true;
    }

    // Surface Android -> pojav_environ->pojavWindow (dipakai pojavInit GLFW).
    // Pakai surface terbaru (bila sudah diganti saat Activity dibuat ulang);
    // fallback ke surface awal dari startGame.
    jobject bridgeSurface = borrowLatestSurface(artEnv);
    bool bridgeSurfaceIsLocal = (bridgeSurface != nullptr);
    if (!bridgeSurface) bridgeSurface = job->surface;
    if (g_pojav.setupBridgeWindow) {
        g_pojav.setupBridgeWindow(artEnv, nullptr, bridgeSurface);
        if (bridgeSurfaceIsLocal && bridgeSurface) artEnv->DeleteLocalRef(bridgeSurface);
        if (artEnv->ExceptionCheck()) {
            artEnv->ExceptionDescribe();
            artEnv->ExceptionClear();
            err = "setupBridgeWindow threw an exception";
            return false;
        }
    } else if (bridgeSurface) {
        if (bridgeSurfaceIsLocal) artEnv->DeleteLocalRef(bridgeSurface);
        err = "setupBridgeWindow symbol missing from libpojavexec.so";
        return false;
    }

    if (!job->gameDir.empty()) {
        if (chdir(job->gameDir.c_str()) != 0) {
            ALOGI("chdir(%s) failed: %s", job->gameDir.c_str(), strerror(errno));
        }
    }
    return true;
}

static std::string jstringToUtf8(JNIEnv *env, jstring s) {
    if (!s) return "";
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

static jclass loadClassWith(JNIEnv *env, jobject loader, jmethodID loadClass,
                            const char *binaryName) {
    if (!loader || !loadClass) return nullptr;
    jstring jname = env->NewStringUTF(binaryName);
    if (!jname) { env->ExceptionClear(); return nullptr; }
    jobject cls = env->CallObjectMethod(loader, loadClass, jname);
    env->DeleteLocalRef(jname);
    if (env->ExceptionCheck()) { env->ExceptionClear(); return nullptr; }
    return (jclass) cls;
}

// URLClassLoader dari AXEL_CLASSPATH — cadangan bila class loader sistem JVM
// tidak membaca -Djava.class.path (FindClass dari thread native bisa memakai
// bootstrap loader dan tidak melihat kelas Minecraft).
static jobject buildClasspathLoader(JNIEnv *env, const std::string &classpath, jobject parent) {
    std::vector<std::string> entries;
    size_t start = 0;
    while (start <= classpath.size()) {
        size_t pos = classpath.find(':', start);
        std::string e = classpath.substr(start, pos == std::string::npos ? std::string::npos : pos - start);
        if (!e.empty()) entries.push_back(e);
        if (pos == std::string::npos) break;
        start = pos + 1;
    }
    if (entries.empty()) return nullptr;
    jclass fileCls = env->FindClass("java/io/File");
    jclass uriCls = env->FindClass("java/net/URI");
    jclass urlCls = env->FindClass("java/net/URL");
    jclass loaderCls = env->FindClass("java/net/URLClassLoader");
    if (!fileCls || !uriCls || !urlCls || !loaderCls) {
        env->ExceptionClear();
        return nullptr;
    }
    jmethodID fileCtor = env->GetMethodID(fileCls, "<init>", "(Ljava/lang/String;)V");
    jmethodID toUri = env->GetMethodID(fileCls, "toURI", "()Ljava/net/URI;");
    jmethodID toUrl = env->GetMethodID(uriCls, "toURL", "()Ljava/net/URL;");
    jmethodID loaderCtor = env->GetMethodID(loaderCls, "<init>",
                                            "([Ljava/net/URL;Ljava/lang/ClassLoader;)V");
    if (!fileCtor || !toUri || !toUrl || !loaderCtor) {
        env->ExceptionClear();
        return nullptr;
    }
    jobjectArray urls = env->NewObjectArray((jsize) entries.size(), urlCls, nullptr);
    if (!urls) { env->ExceptionClear(); return nullptr; }
    for (size_t i = 0; i < entries.size(); ++i) {
        jstring jp = env->NewStringUTF(entries[i].c_str());
        jobject f = env->NewObject(fileCls, fileCtor, jp);
        env->DeleteLocalRef(jp);
        jobject uri = f ? env->CallObjectMethod(f, toUri) : nullptr;
        if (f) env->DeleteLocalRef(f);
        jobject url = uri ? env->CallObjectMethod(uri, toUrl) : nullptr;
        if (uri) env->DeleteLocalRef(uri);
        if (env->ExceptionCheck() || !url) {
            env->ExceptionClear();
            if (url) env->DeleteLocalRef(url);
            env->DeleteLocalRef(urls);
            return nullptr;
        }
        env->SetObjectArrayElement(urls, (jsize) i, url);
        env->DeleteLocalRef(url);
    }
    jobject loader = env->NewObject(loaderCls, loaderCtor, urls, parent);
    env->DeleteLocalRef(urls);
    if (env->ExceptionCheck()) { env->ExceptionClear(); return nullptr; }
    return loader;
}

static void setContextClassLoader(JNIEnv *env, jobject loader) {
    if (!loader) return;
    jclass threadCls = env->FindClass("java/lang/Thread");
    if (!threadCls) { env->ExceptionClear(); return; }
    jmethodID current = env->GetStaticMethodID(threadCls, "currentThread", "()Ljava/lang/Thread;");
    jmethodID setter = env->GetMethodID(threadCls, "setContextClassLoader", "(Ljava/lang/ClassLoader;)V");
    if (current && setter) {
        jobject t = env->CallStaticObjectMethod(threadCls, current);
        if (t) {
            env->CallVoidMethod(t, setter, loader);
            env->DeleteLocalRef(t);
        }
    }
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(threadCls);
}

// Cari kelas utama lewat system class loader, lalu URLClassLoader(classpath)
// sebagai cadangan. Mengembalikan nullptr bila keduanya tidak menemukan kelas.
static jclass resolveMainClass(JNIEnv *env, LaunchJob *job, std::string &via) {
    via.clear();
    jclass clCls = env->FindClass("java/lang/ClassLoader");
    if (!clCls) { env->ExceptionClear(); return nullptr; }
    jmethodID getSys = env->GetStaticMethodID(clCls, "getSystemClassLoader", "()Ljava/lang/ClassLoader;");
    jmethodID loadCls = env->GetMethodID(clCls, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;");
    if (!getSys || !loadCls) {
        env->ExceptionClear();
        env->DeleteLocalRef(clCls);
        return nullptr;
    }
    jobject sysLoader = env->CallStaticObjectMethod(clCls, getSys);
    if (env->ExceptionCheck()) { env->ExceptionClear(); sysLoader = nullptr; }
    jclass mainCls = loadClassWith(env, sysLoader, loadCls, job->mainClass.c_str());
    if (mainCls) {
        via = "system class loader";
        env->DeleteLocalRef(clCls);
        return mainCls; // sysLoader tetap hidup sebagai referensi lokal selama panggilan native
    }
    jobject urlLoader = buildClasspathLoader(env, job->classpath, sysLoader);
    if (urlLoader) {
        mainCls = loadClassWith(env, urlLoader, loadCls, job->mainClass.c_str());
        if (mainCls) {
            setContextClassLoader(env, urlLoader);
            via = "URLClassLoader(classpath)";
        } else {
            env->DeleteLocalRef(urlLoader);
        }
    }
    if (sysLoader) env->DeleteLocalRef(sysLoader);
    env->DeleteLocalRef(clCls);
    return mainCls;
}

static void logMainClassDiagnostics(JNIEnv *env, LaunchJob *job) {
    jclass sysCls = env->FindClass("java/lang/System");
    if (sysCls) {
        jmethodID getProp = env->GetStaticMethodID(sysCls, "getProperty",
                                                    "(Ljava/lang/String;)Ljava/lang/String;");
        if (getProp) {
            jstring key = env->NewStringUTF("java.class.path");
            jstring val = (jstring) env->CallStaticObjectMethod(sysCls, getProp, key);
            if (env->ExceptionCheck()) env->ExceptionClear();
            std::string prop = jstringToUtf8(env, val);
            ALOGE("java.class.path: %zu karakter, %zu entri", prop.size(),
                  (size_t) (std::count(prop.begin(), prop.end(), ':') + 1));
            if (val) env->DeleteLocalRef(val);
            env->DeleteLocalRef(key);
        } else env->ExceptionClear();
        env->DeleteLocalRef(sysCls);
    } else env->ExceptionClear();
    ALOGE("AXEL_CLASSPATH mainClass=%s (%zu entri); 12 entri pertama:",
          job->mainClass.c_str(), (size_t) (std::count(job->classpath.begin(), job->classpath.end(), ':') + 1));
    size_t start = 0; int shown = 0;
    while (start <= job->classpath.size() && shown < 12) {
        size_t pos = job->classpath.find(':', start);
        std::string e = job->classpath.substr(start, pos == std::string::npos ? std::string::npos : pos - start);
        if (!e.empty()) {
            ALOGE("  cp[%d] %s (%s)", shown, e.c_str(), fileExists(e) ? "present" : "MISSING");
            shown++;
        }
        if (pos == std::string::npos) break;
        start = pos + 1;
    }
}

// Panggil mainClass.main(String[]) di JVM yang sudah dibuat.
static bool invokeMain(JNIEnv *env, LaunchJob *job, std::string &err) {
    std::string via;
    jclass mainCls = resolveMainClass(env, job, via);
    if (!mainCls) {
        env->ExceptionClear();
        logMainClassDiagnostics(env, job);
        err = "main class " + job->mainClass + " not found on classpath";
        return false;
    }
    ALOGI("Kelas utama %s dimuat lewat %s", job->mainClass.c_str(), via.c_str());
    jmethodID mainMethod = env->GetStaticMethodID(mainCls, "main", "([Ljava/lang/String;)V");
    if (!mainMethod) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        env->DeleteLocalRef(mainCls);
        err = "main(String[]) method not found in " + job->mainClass;
        return false;
    }
    std::vector<std::string> gargs = splitLines(job->gameArgs);
    jclass strCls = env->FindClass("java/lang/String");
    if (!strCls) {
        env->ExceptionClear();
        env->DeleteLocalRef(mainCls);
        err = "java/lang/String class not found in JVM";
        return false;
    }
    jobjectArray jargs = env->NewObjectArray((jsize) gargs.size(), strCls, nullptr);
    if (!jargs) {
        env->ExceptionClear();
        env->DeleteLocalRef(strCls);
        env->DeleteLocalRef(mainCls);
        err = "failed to build mainClass.main arguments";
        return false;
    }
    for (size_t i = 0; i < gargs.size(); ++i) {
        jstring s = env->NewStringUTF(gargs[i].c_str());
        env->SetObjectArrayElement(jargs, i, s);
        env->DeleteLocalRef(s);
    }
    env->CallStaticVoidMethod(mainCls, mainMethod, jargs);
    bool ok = true;
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        err = "mainClass melempar exception (lihat logcat AxelBridge/AxelJvm)";
        ok = false;
    }
    env->DeleteLocalRef(jargs);
    env->DeleteLocalRef(strCls);
    env->DeleteLocalRef(mainCls);
    return ok;
}

// ── Jalur cadangan: VMLauncher Pojav (JLI_Launch) ────────────────────────────

static void launchViaPojav(LaunchJob *job, ArtThread &art) {
    JNIEnv *artEnv = art.env;
    std::string ldPath = getEnvString("LD_LIBRARY_PATH");
    std::string jvmDir = job->jvmHome + "/lib";
    {
        size_t slash = job->jvmLib.rfind('/');
        if (slash != std::string::npos) jvmDir = job->jvmLib.substr(0, slash);
    }
    if (ldPath.empty()) ldPath = jvmDir;
    std::string fullLd = jvmDir + ":" + ldPath;
    setenv("LD_LIBRARY_PATH", fullLd.c_str(), 1);
    if (g_pojav.setLdLibraryPath) {
        jstring jld = artEnv->NewStringUTF(fullLd.c_str());
        g_pojav.setLdLibraryPath(artEnv, nullptr, jld);
        artEnv->DeleteLocalRef(jld);
        if (artEnv->ExceptionCheck()) { artEnv->ExceptionDescribe(); artEnv->ExceptionClear(); }
    }

    // Susun argv persis seperti Pojav: java + opsi JVM + -cp + classpath +
    // mainClass + argumen game.
    std::vector<std::string> argvS;
    argvS.push_back("java");
    for (auto &a : job->jvmArgs) argvS.push_back(a);
    argvS.push_back("-cp");
    argvS.push_back(job->classpath);
    argvS.push_back(job->mainClass);
    for (auto &g : splitLines(job->gameArgs)) argvS.push_back(g);

    ALOGI("Launching JVM (Pojav fallback): mainClass=%s, %zu args, classpath %zu entries",
          job->mainClass.c_str(), argvS.size(), (size_t) (std::count(job->classpath.begin(), job->classpath.end(), ':') + 1));

    jclass strCls = artEnv->FindClass("java/lang/String");
    if (!strCls) {
        artEnv->ExceptionClear();
        writeCrashReport(job->gameDir, "java/lang/String class not found in ART");
        finishRun("FAILED: java/lang/String class not found in ART");
        cleanupLaunch(job, artEnv);
        detachArt(art);
        return;
    }
    jobjectArray jargs = artEnv->NewObjectArray((jsize) argvS.size(), strCls, nullptr);
    for (size_t i = 0; i < argvS.size() && jargs; ++i) {
        jstring s = artEnv->NewStringUTF(argvS[i].c_str());
        artEnv->SetObjectArrayElement(jargs, i, s);
        artEnv->DeleteLocalRef(s);
    }
    if (artEnv->ExceptionCheck() || !jargs) {
        artEnv->ExceptionDescribe();
        artEnv->ExceptionClear();
        writeCrashReport(job->gameDir, "failed to build VMLauncher.launchJVM arguments");
        finishRun("FAILED: failed to build VMLauncher.launchJVM arguments");
        cleanupLaunch(job, artEnv);
        detachArt(art);
        return;
    }
    artEnv->DeleteLocalRef(strCls);

    g_pojav.vmStarted = true;
    g_vmCreated = true;
    setStatus("RUNNING: " + job->mainClass + " (Pojav/VMLauncher JVM)");
    jint rc = g_pojav.launchJvm(artEnv, nullptr, jargs);
    artEnv->DeleteLocalRef(jargs);
    if (artEnv->ExceptionCheck()) {
        artEnv->ExceptionDescribe();
        artEnv->ExceptionClear();
        writeCrashReport(job->gameDir, "VMLauncher.launchJVM threw an exception");
        finishRun("FAILED: VMLauncher.launchJVM threw an exception (see logcat AxelBridge/AxelJvm)");
    } else if (rc != 0) {
        writeCrashReport(job->gameDir, "Minecraft JVM exited with code " + std::to_string((int) rc));
        finishRun("FAILED: Minecraft JVM exited with code " + std::to_string((int) rc) +
                  " — check logcat tag AxelJvm for the JVM message");
    } else {
        finishRun("FINISHED: Minecraft JVM exited normally (VMLauncher)");
    }
    cleanupLaunch(job, artEnv);
    detachArt(art);
}

static void runPojavLaunch(LaunchJob *job) {
    ArtThread art;
    if (!attachArt(art)) {
        writeCrashReport(job->gameDir, "game thread could not attach to ART");
        finishRun("FAILED: game thread could not attach to ART");
        return;
    }
    std::string err;
    if (!prepareLaunch(job, art.env, false, err)) {
        writeCrashReport(job->gameDir, err);
        finishRun("FAILED: " + err);
        releaseSurfaceRef(job, art.env);
        detachArt(art);
        return;
    }
    launchViaPojav(job, art);
}

// ── MESIN AXEL: JNI_CreateJavaVM + mainClass.main (tanpa JLI_Launch) ─────────
// Lebih ringan dari VMLauncher: tidak ada lapisan java launcher yang mem-parsing
// argv ulang, library JRE yang dimuat hanya inti (jli/java/verify/jvm), opsi JVM
// dari Kotlin diteruskan langsung, dan argumen game dikirim sebagai String[] JNI.
// Bila pembuatan JVM gagal, otomatis jatuh ke VMLauncher Pojav (bila tersedia).
static void runAxelLaunch(LaunchJob *job) {
    ArtThread art;
    if (!attachArt(art)) {
        writeCrashReport(job->gameDir, "game thread could not attach to ART");
        finishRun("FAILED: game thread could not attach to ART");
        return;
    }
    std::string err;
    if (!prepareLaunch(job, art.env, true, err)) {
        writeCrashReport(job->gameDir, err);
        finishRun("FAILED: " + err);
        releaseSurfaceRef(job, art.env);
        detachArt(art);
        return;
    }

    // Susun opsi JVM sekali (tanpa salinan argv): semua opsi JVM dari Kotlin
    // diteruskan, kecuali -cp/-classpath dan -Djava.class.path yang kita atur
    // lewat classpath dari Kotlin.
    std::vector<std::string> opts;
    opts.reserve(job->jvmArgs.size() + 4);
    bool hasJavaHome = false, hasLibPath = false, hasOsName = false;
    for (auto &a : job->jvmArgs) {
        // -cp/-classpath bukan opsi JNI_CreateJavaVM; classpath diatur di bawah.
        if (a.rfind("-cp", 0) == 0 || a.rfind("-classpath", 0) == 0) continue;
        if (a.rfind("-Djava.class.path=", 0) == 0) continue;
        if (a.rfind("-Djava.home=", 0) == 0) hasJavaHome = true;
        if (a.rfind("-Djava.library.path=", 0) == 0) hasLibPath = true;
        if (a.rfind("-Dos.name=", 0) == 0) hasOsName = true;
        opts.push_back(a);
    }
    if (!hasJavaHome) opts.push_back("-Djava.home=" + job->jvmHome);
    if (!hasLibPath) {
        opts.push_back("-Djava.library.path=" + job->libDir + ":" + job->jvmHome +
                       "/lib:" + job->jvmHome + "/lib/server");
    }
    if (!hasOsName) opts.push_back("-Dos.name=Linux");
    opts.push_back("-Djava.class.path=" + job->classpath);

    void *jvmHandle = dlopen(job->jvmLib.c_str(), RTLD_NOW | RTLD_GLOBAL);
    if (!jvmHandle) jvmHandle = dlopen(job->jvmLib.c_str(), RTLD_LAZY | RTLD_GLOBAL);
    typedef jint (*CreateJvmT)(JavaVM **, void **, void *);
    CreateJvmT createJvm = jvmHandle ? (CreateJvmT) dlsym(jvmHandle, "JNI_CreateJavaVM") : nullptr;
    if (!createJvm) {
        if (g_pojav.launchJvm) {
            setStatus("FALLBACK: JNI_CreateJavaVM unavailable, using Pojav VMLauncher");
            loadJreNativeLibs(job->jvmHome, job->jvmLib);
            launchViaPojav(job, art);
            return;
        }
        writeCrashReport(job->gameDir, "JNI_CreateJavaVM symbol missing from libjvm.so");
        finishRun("FAILED: JNI_CreateJavaVM symbol missing from libjvm.so");
        cleanupLaunch(job, art.env);
        detachArt(art);
        return;
    }

    std::vector<JavaVMOption> jopts;
    jopts.reserve(opts.size());
    for (auto &o : opts) {
        JavaVMOption jo;
        jo.optionString = const_cast<char *>(o.c_str());
        jo.extraInfo = nullptr;
        jopts.push_back(jo);
    }
    JavaVMInitArgs vmArgs;
    vmArgs.version = JNI_VERSION_1_6;
    vmArgs.nOptions = (jint) jopts.size();
    vmArgs.options = jopts.data();
    vmArgs.ignoreUnrecognized = JNI_TRUE;

    setStatus("CREATING_JVM: " + std::to_string(jopts.size()) + " options (Axel engine)");
    JavaVM *vm = nullptr;
    JNIEnv *jenv = nullptr;
    jint rc = createJvm(&vm, (void **) &jenv, &vmArgs);
    if (rc != JNI_OK || !jenv) {
        ALOGE("JNI_CreateJavaVM (Axel engine) failed rc=%d", (int) rc);
        if (g_pojav.launchJvm) {
            setStatus("FALLBACK: Axel engine failed (rc=" + std::to_string((int) rc) +
                      "), switching to Pojav VMLauncher");
            loadJreNativeLibs(job->jvmHome, job->jvmLib);
            launchViaPojav(job, art);
            return;
        }
        writeCrashReport(job->gameDir, "JNI_CreateJavaVM rc=" + std::to_string((int) rc));
        finishRun("FAILED: JNI_CreateJavaVM rc=" + std::to_string((int) rc) + " (Axel engine)");
        cleanupLaunch(job, art.env);
        detachArt(art);
        return;
    }

    g_vmCreated = true;
    ALOGI("JVM created by the Axel engine (rc=0, %zu options)", opts.size());
    setStatus("RUNNING: " + job->mainClass + " (Axel engine)");
    std::string mainErr;
    bool ok = invokeMain(jenv, job, mainErr);
    if (ok) finishRun("FINISHED: Minecraft JVM exited normally (Axel engine)");
    else { writeCrashReport(job->gameDir, mainErr); finishRun("FAILED: " + mainErr); }
    cleanupLaunch(job, art.env);
    detachArt(art);
}

static void *gameThread(void *arg) {
    LaunchJob *job = (LaunchJob *) arg;
    // AXEL_ENGINE=pojav = jalur utama VMLauncher Pojav (JLI_Launch, -cp standar);
    // bila tidak diset, mesin Axel (JNI_CreateJavaVM) dipakai dan otomatis jatuh
    // ke VMLauncher Pojav bila pembuatan JVM gagal.
    bool forcePojav = false;
    for (auto &e : job->envVec) {
        if (e == "AXEL_ENGINE=pojav") forcePojav = true;
    }
    if (forcePojav) {
        if (g_pojav.launchJvm) {
            runPojavLaunch(job);
        } else {
            // Bridge Pojav tidak tersedia (mis. libpojavexec.so belum dipasang):
            // jangan diam-diam pindah tanpa catatan; jatuh ke mesin Axel + status jujur.
            setStatus("FALLBACK: Pojav bridge unavailable, using Axel engine");
            runAxelLaunch(job);
        }
    } else {
        runAxelLaunch(job);
    }
    delete job;
    return nullptr;
}

// Dipanggil dari JNI nativeStartGame. Mengembalikan status awal (cepat);
// pekerjaan berat berjalan di pthread di atas.
static std::string startGame(const std::string &runtimeRoot,
                             const std::string &jvmHome,
                             const std::string &libDir,
                             const std::string &classpath,
                             const std::string &mainClass,
                             const std::string &gameArgs,
                             const std::string &gameDir,
                             const std::vector<std::string> &jvmArgs,
                             const std::vector<std::string> &envVec,
                             jobject surfaceGlobalRef) {
    // Cari libjvm.so: JRE17 Pojav (lib/server/libjvm.so), Pojav JRE baru
    // (lib/<arch>/server/libjvm.so: aarch64/arm/amd64), atau layout lama (jvm/libjvm.so).
    std::vector<std::string> candidates = {
        jvmHome + "/lib/server/libjvm.so",
        jvmHome + "/lib/aarch64/server/libjvm.so",
        jvmHome + "/lib/arm/server/libjvm.so",
        jvmHome + "/lib/amd64/server/libjvm.so",
        jvmHome + "/lib/x86_64/server/libjvm.so",
        jvmHome + "/lib/libjvm.so",
        runtimeRoot + "/jvm/libjvm.so",
        runtimeRoot + "/jre17/lib/server/libjvm.so",
        runtimeRoot + "/jre21/lib/aarch64/server/libjvm.so",
        runtimeRoot + "/jre21/lib/arm/server/libjvm.so",
        runtimeRoot + "/jre21/lib/amd64/server/libjvm.so",
    };
    std::string jvmLib;
    for (auto &c : candidates) {
        if (fileExists(c)) { jvmLib = c; break; }
    }
    if (jvmLib.empty()) {
        writeCrashReport(gameDir, "libjvm.so not found in runtime");
        return "NOT_AVAILABLE: libjvm.so not found. Download Pojav JRE17 first "
               "(“Download Pojav JRE17” button in the Play panel).";
    }
    if (classpath.empty()) {
        writeCrashReport(gameDir, "classpath is empty");
        return "NOT_AVAILABLE: classpath is empty — download the Minecraft files from the Instance tab first.";
    }

    // Apakah libpojavexec.so ada? Dipakai untuk memilih jalur peluncuran.
    bool hasPojavExec = fileExists(libDir + "/libpojavexec.so");

    {
        std::lock_guard<std::mutex> lk(g_mu);
        if (g_running) return "ALREADY_RUNNING: game is already running.";
        g_running = true;
    }
    if (g_vmCreated || (hasPojavExec && g_pojav.handle && g_pojav.vmStarted)) {
        writeCrashReport(gameDir, "Minecraft JVM already ran in this process (force stop needed)");
        finishRun("FAILED: Minecraft JVM has already run in this process. " +
                  std::string("Force stop the Axel app, then reopen it to play again."));
        return getStatus();
    }

    bool usePojavEngine = (envValue(envVec, "AXEL_ENGINE") == "pojav") && hasPojavExec && g_pojav.launchJvm;
    setStatus("PREPARING: libjvm=" + jvmLib +
              (usePojavEngine ? " (Pojav/VMLauncher path + bridge)"
               : hasPojavExec ? " (Axel engine + Pojav bridge)" : " (Axel engine without bridge)"));

    LaunchJob *job = new LaunchJob();
    job->runtimeRoot = runtimeRoot;
    job->jvmLib = jvmLib;
    job->jvmHome = jvmHome.empty() ? runtimeRoot + "/jre17" : jvmHome;
    job->libDir = libDir;
    job->classpath = classpath;
    job->mainClass = mainClass.empty() ? "net.minecraft.client.main.Main" : mainClass;
    job->gameArgs = gameArgs;
    job->gameDir = gameDir;
    job->jvmArgs = jvmArgs;
    job->envVec = envVec;
    job->surface = surfaceGlobalRef;

    if (hasPojavExec) {
        // Koordinat kursor untuk input memakai ukuran jendela GLFW yang sama
        // dengan -Dglfwstub.windowWidth/Height dari Kotlin.
        g_input.winW = toInt(envValue(envVec, "AXEL_WINDOW_WIDTH"), 1280);
        g_input.winH = toInt(envValue(envVec, "AXEL_WINDOW_HEIGHT"), 720);
        if (!g_input.handle) {
            // Belum terdaftar (mis. startGame dipanggil tidak lewat nativeStartGame).
            writeCrashReport(gameDir, "Pojav input bridge is not registered");
            finishRun("FAILED: Pojav input bridge is not registered");
            delete job;
            return getStatus();
        }
    }
    // Log JVM (stdout/stderr) dialihkan sekali ke logcat AxelJvm + file log,
    // untuk kedua mesin peluncuran.
    if (!g_outputRedirected) {
        redirectJvmOutput(gameDir);
        g_outputRedirected = true;
    }

    pthread_t th;
    if (pthread_create(&th, nullptr, gameThread, job) != 0) {
        writeCrashReport(gameDir, "pthread_create failed");
        finishRun("FAILED: pthread_create failed");
        delete job;
        return getStatus();
    }
    pthread_detach(th);
    return "STARTING: Minecraft JVM prepared on the game thread";
}

} // namespace axel

// ── JNI ────────────────────────────────────────────────────────────────────
extern "C" JNIEXPORT jstring JNICALL
Java_com_axel_launcher_feature_launch_nativebridge_NativeBridge_nativeStartGame(
    JNIEnv *env, jobject thiz, jobject surface, jobjectArray args, jobjectArray envArr) {
    (void) thiz;
    auto toVec = [&](jobjectArray arr) {
        std::vector<std::string> out;
        if (!arr) return out;
        jsize n = env->GetArrayLength(arr);
        for (jsize i = 0; i < n; ++i) {
            auto item = (jstring) env->GetObjectArrayElement(arr, i);
            if (item) {
                const char *s = env->GetStringUTFChars(item, nullptr);
                out.emplace_back(s ? s : "");
                if (s) env->ReleaseStringUTFChars(item, s);
                env->DeleteLocalRef(item);
            }
        }
        return out;
    };
    std::vector<std::string> jvmArgs = toVec(args);
    std::vector<std::string> envVec = toVec(envArr);

    std::string runtimeRoot = axel::envValue(envVec, "AXEL_RUNTIME_ROOT");
    if (runtimeRoot.empty()) runtimeRoot = "/data/data/com.axel.launcher/files/runtime";
    std::string jvmHome = axel::envValue(envVec, "AXEL_JVM_HOME");
    std::string libDir = axel::envValue(envVec, "AXEL_LIB_DIR");
    if (libDir.empty()) libDir = runtimeRoot + "/lwjgl-bridge";
    std::string classpath = axel::envValue(envVec, "AXEL_CLASSPATH");
    std::string mainClass = axel::envValue(envVec, "AXEL_MAIN_CLASS");
    std::string gameArgs = axel::envValue(envVec, "AXEL_GAME_ARGS");
    std::string gameDir = axel::envValue(envVec, "AXEL_GAME_DIR");

    // Daftarkan bridge input Pojav di ART dari thread Java ini (class loader
    // aplikasi). Bila libpojavexec.so tidak ada, jalur langsung yang dipakai.
    std::string regErr = axel::ensurePojavRegistered(env, libDir);
    if (!regErr.empty() && regErr != "none") {
        axel::writeCrashReport(gameDir, "Pojav bridge could not be loaded: " + regErr);
        std::string msg = "FAILED: Pojav bridge could not be loaded: " + regErr;
        // Kembalikan langsung tanpa memulai thread game.
        return env->NewStringUTF(msg.c_str());
    }

    jobject surfaceRef = surface ? env->NewGlobalRef(surface) : nullptr;
    std::string status = axel::startGame(
        runtimeRoot, jvmHome, libDir, classpath, mainClass, gameArgs, gameDir, jvmArgs, envVec, surfaceRef);
    return env->NewStringUTF(status.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_axel_launcher_feature_launch_nativebridge_NativeBridge_nativeUpdateSurface(
    JNIEnv *env, jobject /*thiz*/, jobject surface) {
    axel::updateBridgeSurface(env, surface);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_axel_launcher_feature_launch_nativebridge_NativeBridge_nativeStatus(
    JNIEnv *env, jobject /*thiz*/) {
    return env->NewStringUTF(axel::getStatus().c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_axel_launcher_feature_launch_nativebridge_NativeBridge_nativeIsJvmUsed(
    JNIEnv * /*env*/, jobject /*thiz*/) {
    // JVM yang sudah dibuat (mesin Axel atau jalur cadangan Pojav) tidak bisa
    // dibuat ulang dalam proses yang sama. UI memakai ini untuk menandai sesi
    // terpakai dan meminta force stop alih-alih menjebak pengguna ke error.
    return (axel::g_vmCreated || axel::g_pojav.vmStarted) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_axel_launcher_feature_launch_nativebridge_NativeBridge_nativeSendInput(
    JNIEnv * /*env*/, jobject /*thiz*/, jint eventType, jfloat a, jfloat b, jfloat c) {
    axel::sendInput((int) eventType, (float) a, (float) b, (float) c);
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM * /*vm*/, void * /*reserved*/) {
    ALOGI("libaxelbridge dimuat (JNI_OnLoad).");
    return JNI_VERSION_1_6;
}
