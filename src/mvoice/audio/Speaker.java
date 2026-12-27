package mvoice.audio;

import org.concentus.OpusDecoder;

import java.util.Map;
import java.util.TreeMap;

/**
 * Голос одного собеседника. Пакеты раскладываются по номерам, поэтому опоздавший и пришедший не по порядку
 * не теряется, если его очередь ещё не прошла. Запас растёт на рваной сети и сокращается на ровной.
 */
final class Speaker {
    private static final int MIN = 3, MAX = 20; // запас от 60 до 400 мс
    private static final int LIMIT = 40;        // больше 800 мс не копим
    private static final int WINDOW = 100;      // раз в 2 с ищем лишнюю задержку
    private static final byte[][] NONE = new byte[0][];

    private final OpusDecoder decoder;
    private final TreeMap<Long, byte[][]> packets = new TreeMap<>();
    private byte[][] current = NONE;
    private int at, buffered, perPacket = 2;
    private long newest = -1, expected = -1;
    private int target = MIN, stretch, lost, hole, spare = LIMIT, ticks;
    private boolean playing, ended;
    private long firstQueued;
    volatile long lastPacket;
    volatile float volume = 1f;

    Speaker() throws Exception {
        decoder = new OpusDecoder(AudioEngine.RATE, 1);
    }

    /** Пакет: [номер 2 байта][число кадров | 0x80, если фраза закончилась] и кадры [длина][Opus]. */
    synchronized void push(byte[] p, long now) {
        int raw = ((p[0] & 0xff) << 8) | (p[1] & 0xff);
        // восстанавливаем полный номер по младшим 16 битам
        long seq = newest < 0 ? raw : newest + (short) (raw - (int) newest);
        if (newest >= 0 && now - lastPacket > 2000 && seq <= newest) {
            // собеседник перезапустил игру, нумерация началась заново
            reset();
            seq = raw;
        }
        if (playing && seq < expected) {
            if (target < MAX && expected - seq < 10) { // опоздал: дальше играем с большим запасом
                target++;
                stretch++;
            }
            return;
        }
        if (seq < 0 || packets.containsKey(seq) || !playing && seq < expected && now - lastPacket < 2000) return;

        int n = p[2] & 0x7f, pos = 3, count = 0;
        byte[][] frames = new byte[Math.min(n, 8)][];
        while (count < frames.length && pos < p.length) {
            int len = p[pos++] & 0xff;
            if (len == 0 || pos + len > p.length) break;
            frames[count] = new byte[len];
            System.arraycopy(p, pos, frames[count++], 0, len);
            pos += len;
        }
        if (count < frames.length) frames = java.util.Arrays.copyOf(frames, count);
        lastPacket = now;
        if (seq > newest) {
            newest = seq;
            ended = (p[2] & 0x80) != 0;
            if (!ended && count > 0) {
                perPacket = count;
                // крупные пакеты приходят редко, один всегда должен быть в запасе
                target = Math.max(target, count + 1);
            }
        }
        if (buffered == 0) firstQueued = now;
        packets.put(seq, frames);
        buffered += count;
        while (buffered > LIMIT && packets.size() > 1) skipPacket();
    }

    private void reset() {
        packets.clear();
        current = NONE;
        at = buffered = 0;
        playing = false;
        newest = expected = -1;
    }

    private void skipPacket() {
        Map.Entry<Long, byte[][]> e = packets.pollFirstEntry();
        buffered -= e.getValue().length;
        expected = Math.max(expected, e.getKey() + 1);
    }

    /** Следующие 20 мс звука в pcm. false — сейчас тишина. */
    synchronized boolean next(short[] pcm, long now) {
        if (!playing) {
            if (packets.isEmpty()) return false;
            if (buffered < target && !ended && now - firstQueued < target * 20 + 40) return false;
            playing = true;
            lost = hole = stretch = 0;
            expected = packets.firstKey();
        }
        if (++ticks >= WINDOW) trim();
        if (stretch > 0) {
            stretch--;
            return decode(null, pcm);
        }
        while (at >= current.length) {
            if (packets.isEmpty()) {
                spare = 0;
                if (ended || ++lost > 3) {
                    playing = false;
                    return false;
                }
                if (lost == 1 && target < MAX) target++;
                return decode(null, pcm);
            }
            long first = packets.firstKey();
            if (first > expected && first - expected <= 3) {
                // пакет потерян: Opus дорисовывает ровно столько, сколько в нём было
                if (hole++ < perPacket) return decode(null, pcm);
                hole = 0;
                expected++;
                continue;
            }
            hole = 0;
            expected = first + 1;
            current = packets.pollFirstEntry().getValue();
            at = 0;
        }
        lost = 0;
        spare = Math.min(spare, buffered);
        buffered--;
        return decode(current[at++], pcm);
    }

    /** Если часть запаса за всё окно ни разу не понадобилась, понемногу убираем задержку. */
    private void trim() {
        int extra = Math.min(4, spare - 3);
        for (int i = 0; i < extra && at < current.length + packets.size(); i++) {
            if (at < current.length) {
                at++;
                buffered--;
            } else if (packets.firstKey() == expected) {
                current = packets.pollFirstEntry().getValue();
                expected++;
                at = 0;
                i--;
            } else break;
        }
        if (extra > 0 && target > Math.max(MIN, perPacket + 1)) target--;
        spare = LIMIT;
        ticks = 0;
    }

    private boolean decode(byte[] f, short[] pcm) {
        try {
            return decoder.decode(f, 0, f == null ? 0 : f.length, pcm, 0, AudioEngine.FRAME, false) == AudioEngine.FRAME;
        } catch (Throwable t) {
            return false;
        }
    }

    synchronized boolean talking(long now) {
        return playing || (!ended && now - lastPacket < 250);
    }
}
