package mvoice.net;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * Общий канал, когда у хоста нет мода. Голос идёт через публичные брокеры, игроки напрямую не соединяются
 * и IP друг друга не узнают: в сообщениях его нет. Канал открытый — в него попадёт любой, кто знает адрес сервера.
 */
public final class Relay implements Link {
    private static final byte HELLO = 1, BYE = 2, AUDIO = 3;
    private static final int ALIVE = 35000, MAX_PEERS = 64, MAX_RATE = 40;

    private final long session = new SecureRandom().nextLong();
    private final String host;
    private final int port;
    private final BiConsumer<String, byte[]> onAudio;
    /** Проверка голоса: отдельная комната, в которой слышно самого себя. */
    private final boolean echo;
    private final Map<Long, Peer> peers = new ConcurrentHashMap<>();
    /** Отдельная очередь, чтобы медленная сеть не тормозила микрофон. */
    private final ArrayBlockingQueue<byte[]> outgoing = new ArrayBlockingQueue<>(8);
    private final long started = System.currentTimeMillis();
    private volatile Set<String> online = Collections.emptySet(), blocked = Collections.emptySet();
    private volatile String name;
    private volatile boolean running = true, announce;
    private volatile Brokers brokers;

    public static Relay test(BiConsumer<String, byte[]> onAudio) {
        return new Relay(null, 0, "", onAudio);
    }

    public Relay(String host, int port, String name, BiConsumer<String, byte[]> onAudio) {
        echo = host == null;
        this.host = host;
        this.port = port;
        this.name = name;
        this.onAudio = onAudio;
        Brokers.thread("mvoice-relay", this::loop);
    }

    private void loop() {
        try {
            Room room = echo ? Room.ofCode("test" + new SecureRandom().nextLong()) : Room.ofServer(host, port);
            if (!running) return;
            Brokers b = brokers = new Brokers(room, "mv" + Long.toHexString(new SecureRandom().nextLong()), () -> announce = true, this::receive);
            if (!running) b.close(message(BYE, new byte[0]));
            long nextHello = 0, nextPing = 0;
            while (running) {
                byte[] audio = outgoing.poll(100, TimeUnit.MILLISECONDS);
                if (audio != null) b.send(message(AUDIO, audio), echo ? testRoute(b.mask(), audio) : route(b.mask()));
                long now = System.currentTimeMillis();
                if (announce || now >= nextHello) {
                    announce = false;
                    nextHello = now + 10000;
                    byte[] n = (name + blockedIds()).getBytes(StandardCharsets.UTF_8);
                    b.send(message(HELLO, ByteBuffer.allocate(1 + n.length).put((byte) b.mask()).put(n).array()), -1);
                }
                if (now >= nextPing) {
                    nextPing = now + 20000;
                    b.ping();
                    peers.values().removeIf(p -> now - p.seen > ALIVE);
                }
            }
        } catch (Exception ignored) {
        }
    }

    // ---- проверка голоса: по 12 секунд через каждый сервер
    private final long[] sentAt = new long[65536];
    private final byte[] sentVia = new byte[65536];
    private final int[] sent = new int[Brokers.COUNT], returned = new int[Brokers.COUNT];
    private final long[] delays = new long[Brokers.COUNT];
    private volatile int delay = -1, testing;

    private int testRoute(int mine, byte[] audio) {
        if (mine == 0) return 0;
        int i = (int) ((System.currentTimeMillis() - started) / 12000 % Brokers.COUNT);
        while ((mine >> i & 1) == 0) i = (i + 1) % Brokers.COUNT;
        int seq = (audio[0] & 0xff) << 8 | audio[1] & 0xff;
        sentAt[seq] = System.currentTimeMillis();
        sentVia[seq] = (byte) i;
        sent[testing = i]++;
        return 1 << i;
    }

    /** Задержка последнего вернувшегося пакета или -1. */
    public int delay() {
        return delay;
    }

    /** Сколько процентов голоса теряется на текущем сервере. */
    public int loss() {
        int s = sent[testing] - 3; // последние ещё в пути
        return s < 10 ? 0 : Math.max(0, 100 - 100 * returned[testing] / s);
    }

    public String report() {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < Brokers.COUNT; i++) {
            s.append(Mqtt.BROKERS[i]).append(' ').append(returned[i]).append('/').append(sent[i])
                    .append(' ').append(returned[i] == 0 ? 0 : delays[i] / returned[i]).append(" ms; ");
        }
        return s.toString();
    }

    /** Наименьший набор брокеров, через который услышат все: обычно хватает одного. */
    private int route(int mine) {
        int use = 0;
        for (int i = 0; i < Brokers.COUNT; i++) {
            int bit = 1 << i;
            if ((mine & bit) == 0) continue;
            for (Peer p : peers.values()) {
                if (visible(p) && (p.brokers & use) == 0 && (p.brokers & bit) != 0) {
                    use |= bit;
                    break;
                }
            }
        }
        return use;
    }

    private void receive(byte[] m) {
        if (m.length < 9) return;
        long id = ByteBuffer.wrap(m, 1, 8).getLong(), now = System.currentTimeMillis();
        if (id == session) {
            if (echo && m[0] == AUDIO && m.length > 11) {
                int seq = (m[9] & 0xff) << 8 | m[10] & 0xff, via = sentVia[seq];
                delay = (int) (now - sentAt[seq]);
                returned[via]++;
                delays[via] += delay;
                onAudio.accept("r", Arrays.copyOfRange(m, 9, m.length));
            }
            return;
        }
        Peer p = peers.get(id);
        if (m[0] == HELLO && m.length > 10) {
            boolean fresh = p == null;
            if (fresh) {
                if (peers.size() >= MAX_PEERS) return;
                p = new Peer(id);
            }
            String[] f = new String(m, 10, m.length - 10, StandardCharsets.UTF_8).split("\n");
            p.name = f[0];
            p.blocksMe = Arrays.asList(f).indexOf(Long.toHexString(session)) > 0;
            p.brokers = m[9];
            p.seen = now;
            if (fresh && peers.putIfAbsent(id, p) == null) announce = true; // новичок сразу узнает о нас
        } else if (p != null && m[0] == BYE) {
            peers.remove(id);
        } else if (p != null && m[0] == AUDIO && visible(p) && !p.blocksMe && p.allow(now)) {
            onAudio.accept(p.key, Arrays.copyOfRange(m, 9, m.length));
        }
    }

    /**
     * Канал общий, и отправить голос «всем, кроме одного» нельзя. Поэтому рядом с ником идёт список тех,
     * кому слушать не надо, и их мод сам не проигрывает звук.
     */
    private String blockedIds() {
        StringBuilder s = new StringBuilder();
        for (Map.Entry<Long, Peer> e : peers.entrySet()) if (blocked.contains(e.getValue().name)) s.append('\n').append(Long.toHexString(e.getKey()));
        return s.toString();
    }

    private byte[] message(byte type, byte[] data) {
        return ByteBuffer.allocate(9 + data.length).put(type).putLong(session).put(data).array();
    }

    private boolean visible(Peer p) {
        return online.contains(p.name);
    }

    @Override
    public void send(byte[] audio) {
        if (!echo && connected() == 0) return;
        while (!outgoing.offer(audio)) outgoing.poll(); // не успеваем — выбрасываем старое
    }

    @Override
    public void stop() {
        running = false;
        Brokers b = brokers;
        if (b != null) b.close(message(BYE, new byte[0]));
    }

    @Override
    public void setOnline(Set<String> names) {
        online = names;
    }

    @Override
    public void setBlocked(Set<String> names) {
        if (names.equals(blocked)) return;
        blocked = names;
        announce = true;
    }

    @Override
    public void setName(String now) {
        if (now.equals(name)) return;
        name = now;
        announce = true;
    }

    @Override
    public String nameOf(String key) {
        for (Peer p : peers.values()) if (p.key.equals(key)) return p.name;
        return null;
    }

    @Override
    public int connected() {
        int n = 0;
        for (Peer p : peers.values()) if (visible(p) && !blocked.contains(p.name)) n++;
        return n;
    }

    @Override
    public List<String> unreachable() {
        return Collections.emptyList();
    }

    @Override
    public boolean relayed() {
        return true;
    }

    @Override
    public boolean offline() {
        Brokers b = brokers;
        return (b == null || b.mask() == 0) && System.currentTimeMillis() - started > 15000;
    }

    /** Сервер, через который идёт голос, или null. */
    public String server() {
        Brokers b = brokers;
        return b == null || b.mask() == 0 ? null : echo && delay >= 0 ? Mqtt.BROKERS[testing].split(":")[0] : b.first();
    }

    private static final class Peer {
        final String key;
        volatile String name = "";
        volatile int brokers;
        volatile boolean blocksMe;
        volatile long seen;
        private long second;
        private int count;

        Peer(long id) {
            key = "r" + Long.toHexString(id);
        }

        synchronized boolean allow(long now) {
            if (now / 1000 != second) {
                second = now / 1000;
                count = 0;
            }
            return ++count <= MAX_RATE * Brokers.COUNT;
        }
    }
}
