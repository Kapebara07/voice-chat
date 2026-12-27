package mvoice.audio;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;
import javax.sound.sampled.TargetDataLine;

/** Запасной вариант для macOS. Работает, только если игра запущена на полной Java. */
final class JavaIO implements AudioIO {
    @Override
    public Stream open(boolean capture, String device) throws Exception {
        AudioFormat fmt = new AudioFormat(48000, 16, 1, true, false);
        TargetDataLine mic = capture ? AudioSystem.getTargetDataLine(fmt) : null;
        SourceDataLine spk = capture ? null : AudioSystem.getSourceDataLine(fmt);
        if (capture) {
            mic.open(fmt, 48000);
            mic.start();
        } else {
            spk.open(fmt, 48000);
            spk.start();
        }
        return new Stream() {
            private byte[] raw = new byte[0];

            private byte[] raw(int n) {
                return raw.length == n * 2 ? raw : (raw = new byte[n * 2]);
            }

            public boolean read(short[] buf, int n) {
                if (mic.available() < n * 2) return false;
                byte[] r = raw(n);
                if (mic.read(r, 0, r.length) < r.length) return false;
                for (int i = 0; i < n; i++) buf[i] = (short) ((r[i * 2] & 0xff) | (r[i * 2 + 1] << 8));
                return true;
            }

            public void write(short[] buf, int n) {
                byte[] r = raw(n);
                for (int i = 0; i < n; i++) {
                    r[i * 2] = (byte) buf[i];
                    r[i * 2 + 1] = (byte) (buf[i] >> 8);
                }
                spk.write(r, 0, r.length);
            }

            public int queued() {
                return (spk.getBufferSize() - spk.available()) / 2;
            }

            public boolean alive() {
                return capture ? mic.isOpen() : spk.isOpen();
            }

            public void close() {
                if (capture) mic.close();
                else spk.close();
            }
        };
    }
}
