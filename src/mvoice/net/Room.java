package mvoice.net;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Comparator;

/**
 * Комната. Имя у брокера и ключ шифрования получаются из одного секрета. В частном канале это код друзей:
 * без него нельзя ни найти комнату, ни подслушать. В общем — адрес сервера, поэтому общий канал открыт всем.
 */
final class Room {
    private static final int NONCE = 12, TAG = 128, ITERATIONS = 200_000;
    private static final SecureRandom random = new SecureRandom();

    final String topic;
    private final SecretKeySpec key;

    static Room ofCode(String code) throws Exception {
        return new Room("code|" + code);
    }

    static Room ofServer(String host, int port) throws Exception {
        if (host.startsWith("steam")) return new Room("server|" + host); // номер лобби уникален, порт не важен
        InetAddress a;
        try {
            // у одного имени бывает несколько адресов, а порядок у всех разный — берём наименьший
            a = Arrays.stream(InetAddress.getAllByName(host)).min(Comparator.comparing(InetAddress::getHostAddress)).get();
        } catch (UnknownHostException e) {
            return new Room("server|" + host + ":" + port);
        }
        byte[] b = a.getAddress();
        boolean vpn = b.length == 4 && (b[0] == 26 || b[0] == 25); // Radmin VPN и Hamachi: адреса уникальны
        boolean local = !vpn && (a.isSiteLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress());
        // адреса вида 192.168.x.x повторяются в разных домах. Свой IP здесь только солит секрет и никуда не уходит
        return new Room("server|" + (local ? Stun.myIp() + "/" : "") + (a.isLoopbackAddress() ? "loopback" : a.getHostAddress()) + ":" + port);
    }

    /** Считается долго нарочно: так код труднее подобрать. Не вызывать из главного потока. */
    private Room(String secret) throws Exception {
        byte[] b = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(
                new PBEKeySpec(secret.toCharArray(), "mvoice-room-4".getBytes(StandardCharsets.UTF_8), ITERATIONS, 256)).getEncoded();
        key = new SecretKeySpec(b, 0, 16, "AES");
        StringBuilder t = new StringBuilder("mvoice/4/");
        for (int i = 16; i < 32; i++) t.append(String.format("%02x", b[i]));
        topic = t.toString();
    }

    byte[] seal(byte[] data) throws Exception {
        byte[] nonce = new byte[NONCE];
        random.nextBytes(nonce);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG, nonce));
        byte[] out = Arrays.copyOf(nonce, NONCE + c.getOutputSize(data.length));
        c.doFinal(data, 0, data.length, out, NONCE);
        return out;
    }

    /** null — чужие или испорченные данные. */
    byte[] open(byte[] b, int len) {
        if (len <= NONCE + TAG / 8) return null;
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG, b, 0, NONCE));
            return c.doFinal(b, NONCE, len - NONCE);
        } catch (Exception e) {
            return null;
        }
    }
}
