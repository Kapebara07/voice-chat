package mvoice.net;

import arc.util.Log;

import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Consumer;

/**
 * Соединение сразу со всеми публичными MQTT-брокерами: если выбирать первый доступный,
 * игроки разойдутся по разным и не найдут друг друга. Наружу уходит только зашифрованное.
 */
final class Brokers {
    static final int COUNT = Mqtt.BROKERS.length;

    private final AtomicReferenceArray<Mqtt> live = new AtomicReferenceArray<>(COUNT);
    private final Room room;
    private final Consumer<byte[]> onMessage;
    private final Runnable onConnect;
    private volatile boolean running = true;

    Brokers(Room room, String id, Runnable onConnect, Consumer<byte[]> onMessage) {
        this.room = room;
        this.onConnect = onConnect;
        this.onMessage = onMessage;
        for (int i = 0; i < COUNT; i++) {
            int n = i;
            thread("mvoice-mqtt", () -> loop(n, id));
        }
    }

    static void thread(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }

    private void loop(int i, String id) {
        String failed = null;
        while (running) {
            try (Mqtt m = new Mqtt(Mqtt.BROKERS[i], id, room.topic)) {
                live.set(i, m);
                failed = null;
                Log.info("[MVoice] connected to @", Mqtt.BROKERS[i]);
                try {
                    if (!running) return;
                    onConnect.run();
                    m.read(raw -> {
                        byte[] plain = room.open(raw, raw.length);
                        if (plain != null) onMessage.accept(plain);
                    });
                } finally {
                    live.set(i, null);
                }
            } catch (Exception e) {
                if (running && !e.toString().equals(failed)) Log.warn("[MVoice] @: @", Mqtt.BROKERS[i], failed = e.toString());
            }
            for (int w = 0; w < 100 && running; w++) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ignored) {
                }
            }
        }
    }

    /** Биты тех брокеров, с которыми сейчас есть связь. */
    int mask() {
        int m = 0;
        for (int i = 0; i < COUNT; i++) if (live.get(i) != null) m |= 1 << i;
        return m;
    }

    /** Адрес первого доступного сервера или null. */
    String first() {
        for (int i = 0; i < COUNT; i++) if (live.get(i) != null) return Mqtt.BROKERS[i].split(":")[0];
        return null;
    }

    /** Отправить через выбранные брокеры. */
    void send(byte[] plain, int mask) {
        try {
            byte[] sealed = room.seal(plain);
            for (int i = 0; i < COUNT; i++) {
                Mqtt m = (mask >> i & 1) == 0 ? null : live.get(i);
                if (m == null) continue;
                try {
                    m.publish(sealed);
                } catch (Exception e) {
                    m.close();
                }
            }
        } catch (Exception ignored) {
        }
    }

    void ping() {
        for (int i = 0; i < COUNT; i++) {
            Mqtt m = live.get(i);
            try {
                if (m != null) m.ping();
            } catch (Exception e) {
                m.close();
            }
        }
    }

    /** Попрощаться и закрыть всё. */
    void close(byte[] bye) {
        running = false;
        thread("mvoice-bye", () -> {
            send(bye, -1);
            for (int i = 0; i < COUNT; i++) {
                Mqtt m = live.get(i);
                if (m != null) m.close();
            }
        });
    }
}
