package net.kdt.pojavlaunch;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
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
 * showExitMessage di sini. Pesan dicatat ke logcat tag AxelExit, ke
 * <filesDir>/logs/axel-exit.txt, dan laporan crash lengkap (kode keluar + ekor
 * log JVM terbaru) ke <storageRoot>/logs/axel-last-exit.txt agar bisa ditampilkan
 * dan disalin pengguna dari panel Mainkan. Tidak pernah melempar exception ke native.
 */
public final class ExitActivity {
    private static final String TAG = "AxelExit";
    private static final int MAX_JVM_LOG_TAIL = 12000;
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
            String msg = "Minecraft JVM exited: code=" + code +
                    (isSignal ? " (signal/abort)" : " (exit or failure)");
            Log.e(TAG, msg);
            Context ctx = context != null ? context : sAppContext;
            if (ctx == null) return;
            String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
            File filesLogs = new File(ctx.getFilesDir(), "logs");
            if (filesLogs.exists() || filesLogs.mkdirs()) {
                append(new File(filesLogs, "axel-exit.txt"), "[" + stamp + "] " + msg + "\n");
            }
            File storage = ctx.getExternalFilesDir(null);
            if (storage == null) storage = ctx.getFilesDir();
            File logsDir = new File(storage, "logs");
            if (logsDir.exists() || logsDir.mkdirs()) {
                // Beri waktu thread log native menyalin sisa stdout/stderr JVM ke file.
                try { Thread.sleep(150); } catch (InterruptedException ignored) {}
                File jvmLog = findNewestJvmLog(storage);
                StringBuilder sb = new StringBuilder();
                sb.append("=== Axel crash report ===\n");
                sb.append("time: ").append(stamp).append('\n');
                sb.append("exit code: ").append(code).append('\n');
                sb.append("signal/abort: ").append(isSignal).append('\n');
                sb.append("detail: ").append(msg).append('\n');
                if (jvmLog != null) {
                    sb.append("jvm log: ").append(jvmLog.getAbsolutePath()).append('\n');
                    sb.append("--- tail of JVM output ---\n");
                    sb.append(tail(jvmLog, MAX_JVM_LOG_TAIL));
                    if (sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
                } else {
                    sb.append("jvm log: not found under ").append(storage.getAbsolutePath()).append('\n');
                }
                write(new File(logsDir, "axel-last-exit.txt"), sb.toString());
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed to record exit message: " + t);
        }
    }

    private static File findNewestJvmLog(File storage) {
        File newest = null;
        File[] inst = new File(storage, "instances").listFiles();
        if (inst != null) {
            for (File dir : inst) {
                if (dir == null || !dir.isDirectory()) continue;
                File log = new File(dir, "game/logs/axel-jvm.log");
                if (log.isFile() && log.length() > 0 &&
                        (newest == null || log.lastModified() > newest.lastModified())) newest = log;
            }
        }
        File shared = new File(storage, "minecraft/logs/axel-jvm.log");
        if (shared.isFile() && shared.length() > 0 &&
                (newest == null || shared.lastModified() > newest.lastModified())) newest = shared;
        return newest;
    }

    private static String tail(File file, int maxBytes) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            long len = raf.length();
            long start = Math.max(0L, len - maxBytes);
            raf.seek(start);
            byte[] buf = new byte[(int) (len - start)];
            raf.readFully(buf);
            return new String(buf, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "(could not read log: " + t + ")\n";
        } finally {
            if (raf != null) try { raf.close(); } catch (Throwable ignored) {}
        }
    }

    private static void append(File f, String text) {
        OutputStreamWriter w = null;
        try {
            w = new OutputStreamWriter(new FileOutputStream(f, true), StandardCharsets.UTF_8);
            w.write(text);
        } catch (Throwable ignored) {
        } finally {
            if (w != null) try { w.close(); } catch (Throwable ignored) {}
        }
    }

    private static void write(File f, String text) {
        OutputStreamWriter w = null;
        try {
            w = new OutputStreamWriter(new FileOutputStream(f, false), StandardCharsets.UTF_8);
            w.write(text);
        } catch (Throwable ignored) {
        } finally {
            if (w != null) try { w.close(); } catch (Throwable ignored) {}
        }
    }
}
