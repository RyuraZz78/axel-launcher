package net.kdt.pojavlaunch;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Stub kelas Pojav yang dicari libpojavexec.so:
 *  - setupExitMethod(Activity/Context) me-resolve "net/kdt/pojavlaunch/ExitActivity"
 *    dan metode statis showExitMessage(Context, int, boolean) + class global ref;
 *  - JREUtils.getExitMethod()/initializeHooks memanggil getAppContext untuk
 *    mendapatkan Context aplikasi.
 *
 * Bila JVM Minecraft berhenti dengan kode != 0 (SIGABRT/exit), native memanggil
 * showExitMessage di sini. Axel tidak membuka Activity terpisah (proses sedang
 * ditutup): pesan dicatat ke logcat tag AxelExit dan file <filesDir>/logs/axel-exit.txt
 * agar penyebabnya bisa diperiksa. Tidak pernah melempar exception ke native.
 */
public final class ExitActivity {
    private static final String TAG = "AxelExit";
    private static volatile Context sAppContext;

    private ExitActivity() {}

    /** Dipanggil AxelApplication.onCreate agar getAppContext() selalu tersedia. */
    public static void init(Context context) {
        if (context != null) sAppContext = context.getApplicationContext();
    }

    /** Dicari JREUtils.getAppContext() lewat JNI (nama & signature wajib cocok). */
    public static Context getAppContext() {
        return sAppContext;
    }

    /** Dicari setupExitMethod lewat JNI: (Landroid/content/Context;IZ)V. */
    public static void showExitMessage(Context context, int code, boolean isSignal) {
        try {
            String msg = "JVM Minecraft berhenti: kode=" + code +
                    (isSignal ? " (sinyal/abort)" : " (exit normal/gagal)");
            Log.e(TAG, msg);
            Context ctx = context != null ? context : sAppContext;
            if (ctx != null) {
                File dir = new File(ctx.getFilesDir(), "logs");
                if (dir.exists() || dir.mkdirs()) {
                    File f = new File(dir, "axel-exit.txt");
                    String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
                    OutputStreamWriter w = new OutputStreamWriter(
                            new FileOutputStream(f, true), StandardCharsets.UTF_8);
                    try {
                        w.write("[" + stamp + "] " + msg + "\n");
                    } finally {
                        w.close();
                    }
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "Gagal mencatat pesan keluar: " + t);
        }
    }
}
