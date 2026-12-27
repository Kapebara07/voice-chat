package mvoice.audio;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Locale;

/** Нативные RNNoise и miniaudio. В Java, встроенной в игру, нет javax.sound, поэтому звук идёт через них. */
final class Native {
    static final int RN_FRAME = 480;

    private static boolean tried, loaded;
    private static String error;

    static native long rnCreate();
    static native void rnDestroy(long p);
    static native float rnProcess(long p, short[] buf, int off);

    static native long open(boolean capture, byte[] device);
    static native byte[] devices(boolean capture);
    static native String describe(int code);
    static native boolean read(long p, short[] buf, int n);
    static native void write(long p, short[] buf, int n);
    static native int queued(long p);
    static native boolean alive(long p);
    static native void close(long p);

    static synchronized boolean load(File dir) {
        if (tried) return loaded;
        tried = true;
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        boolean arm = arch.contains("aarch64") || arch.contains("arm64");
        boolean x64 = arch.equals("amd64") || arch.equals("x86_64");
        String name = null;
        if (os.contains("win") && x64) name = "mvoice_windows_x64.dll";
        else if (os.contains("mac") && (arm || x64)) name = arm ? "mvoice_macos_arm64.dylib" : "mvoice_macos_x64.dylib";
        else if (os.contains("linux") && (arm || x64)) name = arm ? "mvoice_linux_arm64.so" : "mvoice_linux_x64.so";
        if (name == null) {
            error = os + " " + arch;
            return false;
        }
        try (InputStream in = Native.class.getResourceAsStream("/natives/" + name)) {
            if (in == null) throw new IllegalStateException("/natives/" + name);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] b = new byte[16384];
            for (int n; (n = in.read(b)) > 0; ) bytes.write(b, 0, n);
            byte[] lib = bytes.toByteArray();
            // имя зависит от содержимого: новая версия мода не подхватит старый файл
            dir.mkdirs();
            File out = new File(dir, Integer.toHexString(Arrays.hashCode(lib)) + "-" + name);
            if (out.length() != lib.length) {
                File tmp = File.createTempFile("lib", ".tmp", dir);
                Files.write(tmp.toPath(), lib);
                Files.move(tmp.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            System.load(out.getAbsolutePath());
            loaded = true;
        } catch (Throwable t) {
            error = t.toString();
        }
        return loaded;
    }

    static String error() {
        return error;
    }

    private Native() {
    }
}
