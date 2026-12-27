package mvoice.net;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.SecureRandom;

/** Запрос своего внешнего адреса у бесплатных STUN-серверов (RFC 5389). */
final class Stun {
    private static final String[] SERVERS = System.getProperty("mvoice.stun",
            "stun.l.google.com:19302,stun.cloudflare.com:3478,stun1.l.google.com:19302").split(",");
    private static final int COOKIE = 0x2112A442;

    static int count() {
        return SERVERS.length;
    }

    static DatagramPacket request(int server, byte[] id) throws Exception {
        String[] hp = SERVERS[server % SERVERS.length].split(":");
        byte[] b = new byte[20];
        b[1] = 1;
        for (int i = 0; i < 4; i++) b[4 + i] = (byte) (COOKIE >>> (24 - 8 * i));
        System.arraycopy(id, 0, b, 8, 12);
        return new DatagramPacket(b, b.length, InetAddress.getByName(hp[0]), Integer.parseInt(hp[1]));
    }

    /** Свой внешний IP или null. Блокирует до 6 секунд. */
    static String myIp() {
        byte[] id = new byte[12], buf = new byte[600];
        new SecureRandom().nextBytes(id);
        try (DatagramSocket s = new DatagramSocket()) {
            s.setSoTimeout(1000);
            for (int i = 0; i < SERVERS.length * 2; i++) {
                try {
                    s.send(request(i, id));
                    DatagramPacket d = new DatagramPacket(buf, buf.length);
                    s.receive(d);
                    InetSocketAddress a = parse(buf, d.getLength(), id);
                    if (a != null) return a.getAddress().getHostAddress();
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** Адрес из ответа, null — это не ответ на наш запрос. */
    static InetSocketAddress parse(byte[] b, int len, byte[] id) throws Exception {
        if (len < 20 || b[0] != 1 || b[1] != 1) return null;
        for (int i = 0; i < 4; i++) if (b[4 + i] != (byte) (COOKIE >>> (24 - 8 * i))) return null;
        for (int i = 0; i < 12; i++) if (b[8 + i] != id[i]) return null;
        for (int p = 20; p + 4 <= len; ) {
            int type = u16(b, p), size = u16(b, p + 2), v = p + 4;
            if (v + size > len) break;
            if ((type == 0x20 || type == 1) && size >= 8 && b[v + 1] == 1) {
                boolean xor = type == 0x20;
                int port = u16(b, v + 2) ^ (xor ? COOKIE >>> 16 : 0);
                byte[] ip = new byte[4];
                for (int i = 0; i < 4; i++) ip[i] = (byte) (b[v + 4 + i] ^ (xor ? COOKIE >>> (24 - 8 * i) : 0));
                return new InetSocketAddress(InetAddress.getByAddress(ip), port);
            }
            p = v + ((size + 3) & ~3);
        }
        return null;
    }

    private static int u16(byte[] b, int p) {
        return ((b[p] & 0xff) << 8) | (b[p + 1] & 0xff);
    }

    private Stun() {
    }
}
