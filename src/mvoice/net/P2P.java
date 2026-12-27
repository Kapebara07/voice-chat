package mvoice.net;

import arc.util.Log;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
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
 * Частный канал по коду. Через публичные MQTT-брокеры игроки обмениваются адресами,
 * дальше голос идёт между ними по UDP. Если роутеры не дают соединиться, голос идёт через те же брокеры.
 */
public final class P2P implements Link {
    private static final byte PING = 1, PONG = 2, AUDIO = 3;
    private static final int ALIVE = 8000, SIGNAL_ALIVE = 35000, GIVE_UP = 15000, DIRECT_WAIT = 4000;

    private final long session = new SecureRandom().nextLong();
    private final byte[] stunId = new byte[12];
    private final String code;
    private volatile String name;
    private final BiConsumer<String, byte[]> onAudio;
    private final Map<Long, Peer> peers = new ConcurrentHashMap<>();
    private final long started = System.currentTimeMillis();

    private final ArrayBlockingQueue<byte[]> outgoing = new ArrayBlockingQueue<>(8);
    private volatile boolean running = true, renamed;
    private volatile DatagramSocket socket;
    private volatile InetSocketAddress publicAddress;
    private volatile Room room;
    private volatile Brokers brokers;
    private volatile Set<String> online = Collections.emptySet(), blocked = Collections.emptySet();

    public P2P(String code, String name, BiConsumer<String, byte[]> onAudio) {
        this.code = code;
        this.name = name;
        this.onAudio = onAudio;
        new SecureRandom().nextBytes(stunId);
        Brokers.thread("mvoice-p2p", this::loop);
    }

    // ------------------------------------------------------------ для интерфейса

    @Override
    public void setOnline(Set<String> names) {
        online = names;
    }

    @Override
    public void setBlocked(Set<String> names) {
        blocked = names;
    }

    @Override
    public void setName(String now) {
        if (now.equals(name)) return;
        name = now;
        renamed = true;
    }

    @Override
    public String nameOf(String key) {
        for (Peer p : peers.values()) if (p.key.equals(key)) return p.name;
        return null;
    }

    @Override
    public int connected() {
        long now = System.currentTimeMillis();
        int n = 0;
        for (Peer p : peers.values()) if (visible(p) && !blocked.contains(p.name) && (p.alive(now) || viaBroker(p, now))) n++;
        return n;
    }

    @Override
    public List<String> unreachable() {
        long now = System.currentTimeMillis();
        List<String> out = new ArrayList<>();
        for (Peer p : peers.values()) if (visible(p) && !p.alive(now) && !viaBroker(p, now) && now - p.found > GIVE_UP) out.add(p.name);
        return out;
    }

    @Override
    public boolean offline() {
        Brokers b = brokers;
        return (b == null || b.mask() == 0) && System.currentTimeMillis() - started > GIVE_UP;
    }

    @Override
    public boolean relayed() {
        long now = System.currentTimeMillis();
        for (Peer p : peers.values()) if (visible(p) && !blocked.contains(p.name) && viaBroker(p, now)) return true;
        return false;
    }

    /** Напрямую не вышло, но общий брокер есть. */
    private boolean viaBroker(Peer p, long now) {
        Brokers b = brokers;
        return b != null && !p.alive(now) && now - p.found > DIRECT_WAIT && (p.brokers & b.mask()) != 0;
    }

    private boolean visible(Peer p) {
        return online.contains(p.name);
    }

    // ------------------------------------------------------------ работа

    @Override
    public void send(byte[] audio) {
        long now = System.currentTimeMillis();
        byte[] sealed = null;
        List<Peer> far = null;
        for (Peer p : peers.values()) {
            if (visible(p) && !blocked.contains(p.name) && viaBroker(p, now)) {
                if (far == null) far = new ArrayList<>();
                far.add(p);
                continue;
            }
            InetSocketAddress to = p.address;
            if (to == null || !p.alive(now) || !visible(p) || blocked.contains(p.name)) continue;
            if (sealed == null && (sealed = seal(AUDIO, audio)) == null) return;
            udp(sealed, to);
        }
        if (far != null) while (!outgoing.offer(forBroker(audio, far))) outgoing.poll();
    }

    /** Сообщение видят все в комнате, поэтому в нём перечислено, кому оно предназначено. */
    private byte[] forBroker(byte[] audio, List<Peer> to) {
        ByteBuffer b = ByteBuffer.allocate(10 + to.size() * 8 + audio.length).put((byte) 'A').putLong(session).put((byte) to.size());
        for (Peer p : to) b.putLong(p.id);
        return b.put(audio).array();
    }

    /** Отдельный поток: медленный брокер не должен тормозить микрофон. */
    private void sendLoop() {
        try {
            while (running) {
                byte[] m = outgoing.poll(300, TimeUnit.MILLISECONDS);
                Brokers b = brokers;
                if (m == null || b == null) continue;
                int mine = b.mask(), use = 0;
                long now = System.currentTimeMillis();
                for (int i = 0; i < Brokers.COUNT; i++) {
                    for (Peer p : peers.values()) {
                        if ((mine >> i & 1) != 0 && viaBroker(p, now) && (p.brokers & use) == 0 && (p.brokers >> i & 1) != 0) use |= 1 << i;
                    }
                }
                b.send(m, use);
            }
        } catch (InterruptedException ignored) {
        }
    }

    private void fromBroker(byte[] m) {
        ByteBuffer b = ByteBuffer.wrap(m);
        b.get();
        Peer p = peers.get(b.getLong());
        int n = b.get() & 0xff;
        boolean mine = false;
        for (int i = 0; i < n; i++) mine |= b.getLong() == session;
        if (p == null || !mine || !visible(p)) return;
        byte[] audio = new byte[b.remaining()];
        b.get(audio);
        onAudio.accept(p.key, audio);
    }

    @Override
    public void stop() {
        running = false;
        Brokers b = brokers;
        if (b != null) b.close(hello("B"));
        DatagramSocket s = socket;
        if (s != null) s.close();
    }

    private void loop() {
        try {
            socket = new DatagramSocket();
            if (!running) {
                socket.close();
                return;
            }
            Brokers.thread("mvoice-udp", this::receive);
            for (int i = 0; running && publicAddress == null && i < Stun.count() * 2; i++) {
                stun(i);
                for (int w = 0; w < 10 && publicAddress == null; w++) Thread.sleep(100);
            }
            room = Room.ofCode(code);
            if (!running) return;
            brokers = new Brokers(room, "mv" + Long.toHexString(new SecureRandom().nextLong()), () -> renamed = true, this::signal);
            if (!running) brokers.close(hello("B"));

            Brokers.thread("mvoice-send", this::sendLoop);
            for (int tick = 0; running; tick++) {
                long now = System.currentTimeMillis();
                if (tick % 20 == 0 || renamed) {                 // 10 с
                    renamed = false;
                    announce("H");
                }
                if (tick % 40 == 0) stun(tick / 40);             // 20 с: держит порт в роутере открытым
                if (tick % 40 == 0) brokers.ping();
                byte[] ping = null;
                for (Peer p : peers.values()) {
                    if (now - p.lastSignal > SIGNAL_ALIVE && !p.alive(now)) {
                        peers.remove(p.id);
                        continue;
                    }
                    if (p.alive(now) && tick % 4 != 0) continue;
                    if (ping == null && (ping = seal(PING, new byte[0])) == null) break;
                    if (p.alive(now)) udp(ping, p.address);
                    else for (InetSocketAddress a : p.candidates) udp(ping, a);
                }
                Thread.sleep(500);
            }
        } catch (Exception e) {
            if (running) Log.err("[MVoice] direct connection", e);
        }
    }

    // ------------------------------------------------------------ обмен адресами

    private byte[] hello(String kind) {
        InetSocketAddress pub = publicAddress;
        String text = kind + "\n" + Long.toHexString(session) + "\n" + (pub == null ? "" : text(pub.getAddress(), pub.getPort()))
                + "\n" + text(localIp(), socket.getLocalPort()) + "\n" + brokers.mask() + "\n" + name;
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private void announce(String kind) {
        Brokers b = brokers;
        if (b != null) b.send(hello(kind), -1);
    }

    private void signal(byte[] plain) {
        try {
            if (plain[0] == 'A') {
                fromBroker(plain);
                return;
            }
            String[] f = new String(plain, StandardCharsets.UTF_8).split("\n", 6);
            long id = Long.parseUnsignedLong(f[1], 16);
            if (id == session) return;
            if (f[0].equals("B")) {
                peers.remove(id);
                return;
            }
            List<InetSocketAddress> to = new ArrayList<>();
            for (int i = 2; i <= 3; i++) {
                int c = f[i].lastIndexOf(':');
                if (c > 0) to.add(new InetSocketAddress(InetAddress.getByName(f[i].substring(0, c)), Integer.parseInt(f[i].substring(c + 1))));
            }
            Peer p = peers.get(id);
            boolean fresh = p == null;
            if (fresh) {
                if (peers.size() >= 64) return;
                p = new Peer(id);
            }
            p.name = f[5];
            p.brokers = Integer.parseInt(f[4]);
            p.candidates = to;
            p.lastSignal = System.currentTimeMillis();
            if (fresh && peers.putIfAbsent(id, p) == null) announce("H"); // новичок сразу узнает о нас
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------ UDP

    private void stun(int server) {
        DatagramSocket s = socket;
        try {
            s.send(Stun.request(server, stunId));
        } catch (Exception ignored) {
        }
    }

    private void receive() {
        byte[] buf = new byte[1500];
        DatagramSocket s = socket;
        while (running && !s.isClosed()) {
            try {
                DatagramPacket d = new DatagramPacket(buf, buf.length);
                s.receive(d);
                InetSocketAddress mine = Stun.parse(buf, d.getLength(), stunId);
                if (mine != null) {
                    boolean changed = publicAddress != null && !mine.equals(publicAddress);
                    publicAddress = mine;
                    if (changed) announce("H");
                    continue;
                }
                Room r = room;
                byte[] p = r == null ? null : r.open(buf, d.getLength());
                if (p == null || p.length < 9) continue;
                Peer peer = peers.get(ByteBuffer.wrap(p, 1, 8).getLong());
                if (peer == null) continue;
                InetSocketAddress from = (InetSocketAddress) d.getSocketAddress();
                long now = System.currentTimeMillis();
                if (p[0] == PING) {
                    byte[] pong = seal(PONG, new byte[0]);
                    if (pong != null) udp(pong, from);
                } else if (p[0] == PONG) {
                    // связь есть в обе стороны; рабочий адрес без нужды не меняем
                    if (!peer.alive(now) || from.equals(peer.address)) {
                        peer.address = from;
                        peer.lastPong = now;
                    }
                } else if (p[0] == AUDIO && visible(peer)) {
                    onAudio.accept(peer.key, Arrays.copyOfRange(p, 9, p.length));
                }
            } catch (Exception e) {
                if (s.isClosed()) return;
            }
        }
    }

    private byte[] seal(byte type, byte[] data) {
        try {
            return room.seal(ByteBuffer.allocate(9 + data.length).put(type).putLong(session).put(data).array());
        } catch (Exception e) {
            return null;
        }
    }

    private void udp(byte[] data, InetSocketAddress to) {
        try {
            socket.send(new DatagramPacket(data, data.length, to));
        } catch (Exception ignored) {
        }
    }

    private static String text(InetAddress a, int port) {
        return a.getHostAddress() + ":" + port;
    }

    private static InetAddress localIp() {
        try (DatagramSocket s = new DatagramSocket()) {
            s.connect(InetAddress.getByName("8.8.8.8"), 53); // ничего не отправляет, только выбирает сетевую карту
            return s.getLocalAddress();
        } catch (Exception e) {
            return InetAddress.getLoopbackAddress();
        }
    }

    private static final class Peer {
        final long id, found = System.currentTimeMillis();
        final String key;
        volatile String name = "";
        volatile int brokers;
        volatile List<InetSocketAddress> candidates = Collections.emptyList();
        volatile InetSocketAddress address;
        volatile long lastSignal, lastPong;

        Peer(long id) {
            this.id = id;
            key = "p" + Long.toHexString(id);
        }

        boolean alive(long now) {
            return now - lastPong < ALIVE;
        }
    }
}
