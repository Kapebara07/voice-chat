package mvoice.audio;

import arc.util.Log;
import org.concentus.OpusApplication;
import org.concentus.OpusEncoder;
import org.concentus.OpusSignal;

import java.util.ArrayDeque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** Микрофон → RNNoise → Opus → сеть и обратно: сеть → Opus → сведение → динамики. */
public final class AudioEngine {
    static final int RATE = 48000;
    static final int FRAME = 960; // 20 мс
    /** Бесплатные брокеры пропускают около 10 сообщений в секунду, остальное молча выбрасывают. 120 мс в пакете — 8,3. */
    private static final int MAX_PER_PACKET = 6;
    private static final int PREROLL = 3;    // 60 мс до срабатывания, чтобы не съедать начало слова
    private static final int MAX_SPEAKERS = 64;

    private static volatile AudioIO io;

    // управление из главного потока
    public volatile boolean capture, playback;
    public volatile boolean pushToTalk, byVoice, denoise = true;
    public volatile float threshold = 0.6f, micGain = 1f, volume = 1f;
    /** Голос тише этого (в дБ) поднимается до него. {@link AutoGain#OFF} и ниже — не трогать. */
    public volatile float quietBelow = -30f;
    public volatile String micDevice = "", outDevice = "";
    public volatile Consumer<byte[]> sink;
    /** Экономный режим для посредника: реже пакеты, ниже битрейт. */
    public volatile boolean thrifty;

    // состояние для интерфейса
    public volatile boolean transmitting;
    /** Громкость 0..1: rawLevel — до шумодава, level — после. */
    public volatile float level, rawLevel, speech;
    /** На сколько дБ сейчас поднят тихий голос. */
    public volatile float boost;
    /** Самый громкий сэмпл с открытия микрофона: 0 означает, что устройство отдаёт пустоту. */
    public volatile int peak;
    private volatile long micSince;
    private volatile int beep;
    public volatile String micError, outError;

    private int seq; // общий, чтобы не сбрасывался при переоткрытии микрофона
    private final Map<String, Speaker> speakers = new ConcurrentHashMap<>();

    public AudioEngine(AudioIO io) {
        AudioEngine.io = io;
        thread("mvoice-mic", this::captureLoop);
        thread("mvoice-out", this::playLoop);
    }

    private static void thread(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------ собеседники

    public void receive(String key, byte[] packet) {
        if (!playback || packet.length < 3) return;
        Speaker s = speakers.get(key);
        if (s == null) {
            if (speakers.size() >= MAX_SPEAKERS) return;
            try {
                s = new Speaker();
            } catch (Exception e) {
                return;
            }
            Speaker old = speakers.putIfAbsent(key, s);
            if (old != null) s = old;
        }
        s.push(packet, System.currentTimeMillis());
    }

    public Iterable<String> speakers() {
        return speakers.keySet();
    }

    public void setVolume(String key, float v) {
        Speaker s = speakers.get(key);
        if (s != null) s.volume = v;
    }

    /** Слышно ли собеседника прямо сейчас. */
    public boolean audible(String key) {
        Speaker s = speakers.get(key);
        return s != null && s.volume > 0.01f && s.talking(System.currentTimeMillis());
    }

    public void clear() {
        speakers.clear();
    }

    // ------------------------------------------------------------ микрофон

    private void captureLoop() {
        while (true) {
            if (!capture) {
                micError = null;
                pause(50);
                continue;
            }
            try {
                captureSession();
                micError = null;
            } catch (Throwable t) {
                if (micError == null) Log.err("[MVoice] microphone: @", t);
                micError = String.valueOf(t.getMessage());
                transmitting = false;
                level = rawLevel = 0;
                for (int i = 0; i < 30 && capture; i++) pause(100); // повтор через 3 с
            }
        }
    }

    private void captureSession() throws Exception {
        OpusEncoder enc = new OpusEncoder(RATE, 1, OpusApplication.OPUS_APPLICATION_VOIP);
        enc.setBitrate(24000);
        enc.setSignalType(OpusSignal.OPUS_SIGNAL_VOICE);
        enc.setComplexity(5);

        String device = micDevice;
        AudioIO.Stream mic = io.open(true, device);
        peak = 0;
        micSince = System.currentTimeMillis();
        long rn = 0;
        try {
            rn = Native.rnCreate();
        } catch (UnsatisfiedLinkError ignored) {
        }
        try {
            Packer out = new Packer(enc);
            ArrayDeque<short[]> before = new ArrayDeque<>();
            short[] pcm = new short[FRAME], clean = new short[FRAME];
            long hold = 0, lastData = System.currentTimeMillis();
            boolean talking = false;
            AutoGain auto = new AutoGain();
            float lastGain = micGain;

            while (capture && device.equals(micDevice)) {
                long now = System.currentTimeMillis();
                if (!mic.read(pcm, FRAME)) {
                    if (!mic.alive() || now - lastData > 3000) throw new Exception("no data");
                    pause(4);
                    continue;
                }
                lastData = now;
                micError = null;

                System.arraycopy(pcm, 0, clean, 0, FRAME);
                float p = 1f;
                if (rn != 0) p = Math.max(Native.rnProcess(rn, clean, 0), Native.rnProcess(rn, clean, Native.RN_FRAME));
                short[] src = denoise ? clean : pcm;
                boost = auto.next(src, micGain, quietBelow, rn != 0 ? p > 0.5f : AutoGain.db(src) > -50f, denoise && rn != 0);
                float gain = micGain * AutoGain.ratio(boost);
                rawLevel = level(pcm, gain);
                for (short v : pcm) if (Math.abs(v) > peak) peak = Math.abs(v);
                for (int i = 0; i < FRAME; i++) {
                    // громкость меняется плавно за 5 мс, иначе слышны щелчки
                    float g = i < 240 ? lastGain + (gain - lastGain) * i / 240f : gain;
                    src[i] = clip(src[i] * g);
                }
                lastGain = gain;
                level = level(src, 1f);
                speech = rn != 0 ? p : (level > 0.45f ? 1f : 0f);

                Consumer<byte[]> to = sink;
                if (byVoice ? speech >= threshold && level > 0.15f : pushToTalk) hold = now + (byVoice ? 400 : 120);
                boolean talk = to != null && now < hold;
                if (talk) {
                    if (!talking) while (!before.isEmpty()) out.add(before.poll(), to);
                    out.add(src, to);
                } else {
                    if (talking && to != null) out.end(to);
                    if (byVoice) {
                        before.add(src.clone());
                        while (before.size() > PREROLL) before.poll();
                    } else before.clear();
                }
                transmitting = talking = talk;
            }
            if (talking && sink != null) out.end(sink);
        } finally {
            micSince = 0;
            transmitting = false;
            level = rawLevel = speech = boost = 0;
            mic.close();
            if (rn != 0) Native.rnDestroy(rn);
        }
    }

    /** Кодирует кадры и складывает их в пакеты. */
    private final class Packer {
        private final OpusEncoder enc;
        private final byte[] buf = new byte[3 + MAX_PER_PACKET * 256];
        private int pos = 3, frames, perPacket = 2;

        Packer(OpusEncoder enc) {
            this.enc = enc;
        }

        void add(short[] pcm, Consumer<byte[]> to) throws Exception {
            boolean save = thrifty;
            perPacket = save ? MAX_PER_PACKET : 2;
            enc.setBitrate(save ? 16000 : 24000);
            int len = enc.encode(pcm, 0, FRAME, buf, pos + 1, 255);
            if (len <= 0) return;
            buf[pos] = (byte) len;
            pos += len + 1;
            if (++frames >= perPacket) send(to, 0);
        }

        void end(Consumer<byte[]> to) {
            send(to, 0x80);
        }

        private void send(Consumer<byte[]> to, int flag) {
            byte[] p = java.util.Arrays.copyOf(buf, pos);
            p[0] = (byte) (seq >> 8);
            p[1] = (byte) seq++;
            p[2] = (byte) (frames | flag);
            pos = 3;
            frames = 0;
            to.accept(p);
        }
    }

    // ------------------------------------------------------------ динамики

    private void playLoop() {
        while (true) {
            if (!playback) {
                outError = null;
                pause(50);
                continue;
            }
            AudioIO.Stream out = null;
            try {
                String device = outDevice;
                out = io.open(false, device);
                outError = null;
                short[] pcm = new short[FRAME], mixed = new short[FRAME];
                float[] mix = new float[FRAME];
                while (playback && device.equals(outDevice)) {
                    if (!out.alive()) throw new Exception("device lost");
                    if (out.queued() >= FRAME * 3) {
                        pause(4);
                        continue;
                    }
                    long now = System.currentTimeMillis();
                    java.util.Arrays.fill(mix, 0);
                    for (Speaker s : speakers.values()) {
                        if (!s.next(pcm, now)) continue;
                        float v = s.volume * volume;
                        for (int i = 0; i < FRAME; i++) mix[i] += pcm[i] * v;
                    }
                    if (beep > 0) {
                        for (int i = 0; i < FRAME; i++) mix[i] += (float) (5000 * Math.sin((beep * FRAME - i) * 2 * Math.PI * 600 / RATE)) * volume;
                        beep--;
                    }
                    speakers.values().removeIf(s -> now - s.lastPacket > 15000);
                    for (int i = 0; i < FRAME; i++) mixed[i] = clip(mix[i]);
                    out.write(mixed, FRAME);
                }
            } catch (Throwable t) {
                if (outError == null) Log.err("[MVoice] speakers: @", t);
                outError = String.valueOf(t.getMessage());
            } finally {
                if (out != null) out.close();
            }
            if (outError != null) for (int i = 0; i < 30 && playback; i++) pause(100);
        }
    }

    /** Громкость кадра в децибелах, сжатая в 0..1: от -60 дБ до 0. */
    private static float level(short[] pcm, float gain) {
        double sum = 0;
        for (short v : pcm) sum += (double) v * v;
        double rms = Math.sqrt(sum / pcm.length) * gain;
        return rms < 33 ? 0f : (float) Math.min(1, 1 + Math.log10(rms / 32768) / 3);
    }

    /** Микрофон открыт, но отдаёт ровную пустоту: выключен кнопкой или запрещён в Windows. */
    public boolean micSilent() {
        return capture && micError == null && micSince > 0 && peak == 0 && System.currentTimeMillis() - micSince > 2500;
    }

    /** Короткий сигнал в наушники, чтобы проверить их. */
    public void beep() {
        beep = RATE / 2 / FRAME;
    }

    public String[] devices(boolean mic) {
        return io.devices(mic);
    }

    private static short clip(float v) {
        return (short) Math.max(-32768, Math.min(32767, v));
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }
}
