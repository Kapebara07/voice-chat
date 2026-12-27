package mvoice.net;

import arc.Core;
import arc.struct.IntMap;
import arc.struct.IntSet;
import arc.util.Ratekeeper;
import arc.util.Strings;
import mindustry.Vars;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Player;

import java.util.Base64;
import java.util.function.BiConsumer;

/** Голос через хоста по обычному игровому соединению. Нужен мод у хоста. */
public final class HostTransport {
    private static final String HELLO = "mvoice-hello", OK = "mvoice-ok", AUDIO = "mvoice-a", BLOCK = "mvoice-block", PROTOCOL = "2";
    private static final int MAX_LENGTH = 800;

    /** Игроки с модом. Заполняется только на стороне хоста. */
    private static final IntMap<Ratekeeper> listeners = new IntMap<>();
    /** Чей голос кому не пересылать. */
    private static final IntMap<IntSet> blocks = new IntMap<>();
    /** (id игрока, пакет); null на выделенном сервере. */
    private static BiConsumer<Integer, byte[]> receiver;

    public static void register(BiConsumer<Integer, byte[]> onAudio, Runnable onHostHasMod) {
        receiver = onAudio;
        Vars.netServer.addPacketHandler(HELLO, (player, s) -> {
            if (player.con == null || !PROTOCOL.equals(s)) return;
            if (!listeners.containsKey(player.id)) listeners.put(player.id, new Ratekeeper());
            Call.clientPacketReliable(player.con, OK, PROTOCOL);
        });
        Vars.netServer.addPacketHandler(AUDIO, (player, s) -> {
            Ratekeeper rate = listeners.get(player.id);
            // обычная речь — 25 пакетов в секунду, лишнее не рассылаем
            if (rate == null || s == null || s.length() > MAX_LENGTH || !rate.allow(1000, 40)) return;
            relay(player.id, s);
        });

        Vars.netServer.addPacketHandler(BLOCK, (player, s) -> {
            if (s != null && s.length() < 1000 && listeners.containsKey(player.id)) setBlocks(player.id, s);
        });

        if (Vars.netClient == null || onAudio == null) return;
        Vars.netClient.addPacketHandler(OK, s -> {
            if (PROTOCOL.equals(s)) onHostHasMod.run();
        });
        Vars.netClient.addPacketHandler(AUDIO, s -> {
            int i = s == null ? -1 : s.indexOf(':');
            if (i <= 0) return;
            try {
                deliver(Integer.parseInt(s.substring(0, i)), s.substring(i + 1));
            } catch (NumberFormatException ignored) {
            }
        });
    }

    private static void relay(int from, String audio) {
        IntSet deaf = blocks.get(from);
        String out = from + ":" + audio;
        for (Player p : Groups.player) {
            if (p.id != from && p.con != null && listeners.containsKey(p.id) && (deaf == null || !deaf.contains(p.id))) Call.clientPacketUnreliable(p.con, AUDIO, out);
        }
        if (receiver != null && Vars.player != null && Vars.player.id != from && (deaf == null || !deaf.contains(Vars.player.id))) deliver(from, audio);
    }

    private static void setBlocks(int from, String ids) {
        IntSet set = new IntSet();
        for (String s : ids.split(",")) {
            int id = Strings.parseInt(s, -1);
            if (id >= 0) set.add(id);
        }
        blocks.put(from, set);
    }

    /** Сказать хосту, кому не пересылать наш голос. */
    public static void block(String ids) {
        if (Vars.net.server()) setBlocks(Vars.player.id, ids);
        else Call.serverPacketReliable(BLOCK, ids);
    }

    private static void deliver(int from, String audio) {
        try {
            receiver.accept(from, Base64.getDecoder().decode(audio));
        } catch (IllegalArgumentException ignored) {
        }
    }

    /** Отправить свой голос. Вызывается из потока микрофона. */
    public static void send(byte[] packet) {
        String s = Base64.getEncoder().encodeToString(packet);
        Core.app.post(() -> {
            if (Vars.net.server()) relay(Vars.player.id, s);
            else if (Vars.net.client()) Call.serverPacketUnreliable(AUDIO, s);
        });
    }

    public static void hello() {
        Call.serverPacketReliable(HELLO, PROTOCOL);
    }

    public static int listenerCount() {
        return listeners.size;
    }

    public static void left(int id) {
        listeners.remove(id);
        blocks.remove(id);
    }

    public static void reset() {
        listeners.clear();
        blocks.clear();
    }

    private HostTransport() {
    }
}
