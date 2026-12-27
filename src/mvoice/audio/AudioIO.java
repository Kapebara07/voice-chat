package mvoice.audio;

import arc.util.Log;

import java.io.File;
import java.nio.charset.StandardCharsets;

/** Микрофон и динамики: 48 кГц, моно, 16 бит. */
public interface AudioIO {
    /** @param device имя из devices, пустая строка — устройство по умолчанию */
    Stream open(boolean capture, String device) throws Exception;

    /** Названия устройств. Может занять долю секунды, не вызывать из главного потока. */
    default String[] devices(boolean capture) {
        return new String[0];
    }

    interface Stream {
        /** Читает ровно n сэмплов. false — столько ещё не накопилось. */
        boolean read(short[] buf, int n);

        void write(short[] buf, int n);

        /** Сколько сэмплов ждут воспроизведения. */
        int queued();

        /** false — устройство отключили. */
        boolean alive();

        void close();
    }

    /** Звук через miniaudio, на macOS — через Java, если в ней есть звуковой модуль. null, если звука нет. */
    static AudioIO create(File dir) {
        if (!Native.load(dir)) Log.err("[MVoice] native library: @", Native.error());
        else {
            try {
                Native.describe(0);
                return new NativeIO();
            } catch (UnsatisfiedLinkError ignored) {
                // сборка для macOS содержит только RNNoise
            }
        }
        try {
            Class.forName("javax.sound.sampled.AudioSystem");
            return new JavaIO();
        } catch (Throwable t) {
            return null;
        }
    }

    final class NativeIO implements AudioIO {
        @Override
        public String[] devices(boolean capture) {
            byte[] b = Native.devices(capture);
            return b == null || b.length == 0 ? new String[0] : new String(b, StandardCharsets.UTF_8).trim().split("\n");
        }

        @Override
        public Stream open(boolean capture, String device) throws Exception {
            long p = Native.open(capture, device.getBytes(StandardCharsets.UTF_8));
            if (p <= 0) throw new Exception(Native.describe((int) p));
            return new Stream() {
                public boolean read(short[] buf, int n) {
                    return Native.read(p, buf, n);
                }

                public void write(short[] buf, int n) {
                    Native.write(p, buf, n);
                }

                public int queued() {
                    return Native.queued(p);
                }

                public boolean alive() {
                    return Native.alive(p);
                }

                public void close() {
                    Native.close(p);
                }
            };
        }
    }
}
