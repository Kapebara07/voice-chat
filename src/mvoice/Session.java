package mvoice;

import arc.Core;
import arc.math.Mathf;
import arc.util.Log;
import arc.util.Strings;
import arc.util.Time;
import mindustry.Vars;
import mindustry.gen.Groups;
import mindustry.gen.Player;
import mvoice.audio.AudioEngine;
import mvoice.net.HostTransport;
import mvoice.net.Link;
import mvoice.net.P2P;
import mvoice.net.Relay;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;

/** Решает, каким путём идёт голос. Каждый кадр сверяется с состоянием игры, а не полагается на события. */
final class Session {
    /** relay — общий канал через посредника, direct — частный по коду, noCode — частный выбран, а кода нет. */
    enum Mode {off, asking, hosting, viaHost, relay, direct, noCode}

    private static final int HELLO_EVERY = 1500, ASK_FOR = 4500;

    final AudioEngine engine;
    Mode mode = Mode.off;
    Link link;
    /** Идёт проверка голоса из настроек. */
    Link test;

    private String host, usedCode = "";
    private int port;
    private boolean hostKnown;
    private long askedAt, lastHello, lastNames, lastLink;
    private Set<String> ignored = new HashSet<>();
    private String sentBlocks = "";
    private int lastCount = -1;

    Session(AudioEngine engine) {
        this.engine = engine;
    }

    void connecting(String ip, int port) {
        close();
        host = ip;
        this.port = port;
        hostKnown = false;
    }

    /**
     * Соединение установлено. В лобби Steam по приглашению игра не сообщает адрес заранее,
     * а id хоста одинаков у всех, как бы они ни вошли.
     */
    void connected(String address) {
        if (address != null && address.startsWith("steam")) connecting(address, 0);
    }

    void hostHasMod() {
        if (!Vars.net.client()) return;
        hostKnown = true;
        if (mode == Mode.asking || mode == Mode.relay) open(Mode.viaHost);
    }

    /** Мир загружен заново (новая карта): хост мог перезапуститься, напоминаем о себе. */
    void worldLoaded() {
        lastHello = 0;
        if (hostKnown && Vars.net.client()) {
            HostTransport.hello();
            sentBlocks = "";
        }
    }

    void startTest(Link link, Consumer<byte[]> sink) {
        close();
        test = link;
        engine.thrifty = true;
        engine.sink = sink;
    }

    void stopTest() {
        if (test == null) return;
        test.stop();
        test = null;
        engine.sink = null;
        engine.clear();
    }

    void update() {
        if (test != null) return;
        boolean on = Core.settings.getBool(Config.enabled);
        if (!on || !Vars.net.active()) {
            if (mode != Mode.off) close();
        } else if (Vars.net.server() || !Vars.netClient.isConnecting() && Vars.state.isGame() && Vars.player.isAdded()) {
            if (Core.settings.getBool(Config.isPrivate)) updatePrivate();
            else updatePublic();
        }

        if (mode != Mode.off && Time.timeSinceMillis(lastNames) > 500) {
            lastNames = Time.millis();
            ignored = Config.names(Config.ignored);
            Set<String> blocked = Config.names(Config.blocked);
            if (mode == Mode.hosting || mode == Mode.viaHost) sendBlocks(blocked);
        }
        if (link != null && Time.timeSinceMillis(lastLink) > 500) {
            lastLink = Time.millis();
            engine.thrifty = link.relayed();
            link.setBlocked(Config.names(Config.blocked));
            Set<String> names = new HashSet<>();
            for (Player p : Groups.player) if (!p.isLocal()) names.add(plain(p));
            link.setOnline(names);
            link.setName(plain(Vars.player));
            int n = link.connected();
            if (n != lastCount) Log.info("[MVoice] players in the channel: @", lastCount = n);
        }
        updateVolumes();
    }

    private void sendBlocks(Set<String> names) {
        StringBuilder ids = new StringBuilder();
        for (Player p : Groups.player) if (!p.isLocal() && names.contains(plain(p))) ids.append(p.id).append(',');
        if (ids.toString().equals(sentBlocks)) return;
        HostTransport.block(sentBlocks = ids.toString());
    }

    private void updatePrivate() {
        if (mode == Mode.direct || mode == Mode.noCode) {
            if (Core.scene.hasField() || Config.code().equals(usedCode)) return; // код ещё вводят или он прежний
        }
        usedCode = Config.code();
        open(usedCode.isEmpty() ? Mode.noCode : Mode.direct);
    }

    private void updatePublic() {
        if (Vars.net.server()) {
            if (mode != Mode.hosting) open(Mode.hosting);
            return;
        }
        if (mode == Mode.viaHost || mode == Mode.relay) return;
        if (hostKnown) {
            open(Mode.viaHost);
            return;
        }
        long now = Time.millis();
        if (mode != Mode.asking) {
            open(Mode.asking);
            askedAt = now;
            lastHello = 0;
        }
        if (now - lastHello > HELLO_EVERY) {
            HostTransport.hello();
            lastHello = now;
        }
        if (now - askedAt > ASK_FOR && host != null) open(Mode.relay);
    }

    private void open(Mode next) {
        close();
        mode = next;
        Log.info("[MVoice] mode: @", next);
        engine.thrifty = next == Mode.relay;
        if (next == Mode.relay) link = new Relay(host, port, plain(Vars.player), engine::receive);
        if (next == Mode.direct) link = new P2P(usedCode, plain(Vars.player), engine::receive);
        if (link != null) engine.sink = link::send;
        else if (next == Mode.hosting || next == Mode.viaHost) engine.sink = HostTransport::send;
    }

    /** Голос от хоста. В частном канале общий не слышно. */
    void fromHost(int id, byte[] audio) {
        if (mode == Mode.hosting || mode == Mode.viaHost) engine.receive("h" + id, audio);
    }

    void close() {
        // список игроков с модом у хоста нужен, пока сервер открыт
        if (!Vars.net.server()) HostTransport.reset();
        engine.sink = null;
        engine.clear();
        if (link != null) link.stop();
        link = null;
        sentBlocks = "";
        lastCount = -1;
        mode = Mode.off;
    }

    boolean live() {
        return mode == Mode.hosting || mode == Mode.viaHost || mode == Mode.relay || mode == Mode.direct;
    }

    private void updateVolumes() {
        int range = Core.settings.getInt(Config.range);
        for (String key : engine.speakers()) {
            Player p = player(key);
            if (p != null && ignored.contains(plain(p))) {
                engine.setVolume(key, 0f);
                continue;
            }
            engine.setVolume(key, p == null || range == 0 ? 1f : Mathf.clamp(1.2f * (1f - p.dst(Vars.player) / (range * Vars.tilesize))));
        }
    }

    Player player(String key) {
        if (key.startsWith("h")) return Groups.player.getByID(Strings.parseInt(key.substring(1), -1));
        String name = link == null ? null : link.nameOf(key);
        return name == null ? null : Groups.player.find(p -> plain(p).equals(name));
    }

    static String plain(Player p) {
        return Strings.stripColors(p.name).replace('\n', ' ');
    }
}
