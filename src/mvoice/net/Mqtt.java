package mvoice.net;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Arrays;
import java.util.function.Consumer;

/** Минимальный клиент MQTT 3.1.1, QoS 0: одна тема, отправка и приём. */
final class Mqtt implements Closeable {
    static final String[] BROKERS = System.getProperty("mvoice.brokers",
            "broker.emqx.io:1883,broker.hivemq.com:1883,test.mosquitto.org:1883").split(",");
    private static final int MAX_PACKET = 4096;

    private final Socket socket = new Socket();
    private final DataInputStream in;
    private final String topic;

    Mqtt(String broker, String clientId, String topic) throws IOException {
        this.topic = topic;
        try {
            String[] hp = broker.split(":");
            socket.connect(new InetSocketAddress(hp[0], Integer.parseInt(hp[1])), 5000);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(6000);
            in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));

            ByteArrayOutputStream b = new ByteArrayOutputStream();
            DataOutputStream d = new DataOutputStream(b);
            d.writeUTF("MQTT");
            d.writeByte(4);
            d.writeByte(2); // clean session
            d.writeShort(60);
            d.writeUTF(clientId);
            send(0x10, b.toByteArray());
            int type = in.readUnsignedByte();
            byte[] ack = body();
            if (type != 0x20 || ack.length < 2 || ack[1] != 0) throw new IOException("refused");

            b.reset();
            d.writeShort(1);
            d.writeUTF(topic);
            d.writeByte(0);
            send(0x82, b.toByteArray());
            socket.setSoTimeout(50000); // ответ на ping приходит чаще, иначе связь потеряна
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    /** Читает сообщения, пока соединение живо. */
    void read(Consumer<byte[]> onMessage) throws IOException {
        while (true) {
            int type = in.readUnsignedByte();
            byte[] b = body();
            if ((type & 0xF0) != 0x30 || b.length < 2) continue;
            int at = 2 + (((b[0] & 0xff) << 8) | (b[1] & 0xff)) + ((type & 6) != 0 ? 2 : 0);
            if (at <= b.length) onMessage.accept(Arrays.copyOfRange(b, at, b.length));
        }
    }

    void publish(byte[] message) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(b);
        d.writeUTF(topic);
        d.write(message);
        send(0x30, b.toByteArray());
    }

    void ping() throws IOException {
        send(0xC0, new byte[0]);
    }

    private synchronized void send(int header, byte[] body) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(body.length + 5);
        b.write(header);
        int len = body.length;
        do {
            int digit = len & 127;
            len >>= 7;
            b.write(len > 0 ? digit | 128 : digit);
        } while (len > 0);
        b.write(body);
        socket.getOutputStream().write(b.toByteArray());
    }

    private byte[] body() throws IOException {
        int len = 0, shift = 0, d;
        do {
            d = in.readUnsignedByte();
            len |= (d & 127) << shift;
            shift += 7;
        } while ((d & 128) != 0 && shift < 28);
        if (len > MAX_PACKET) throw new IOException("packet too large");
        byte[] b = new byte[len];
        in.readFully(b);
        return b;
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}
