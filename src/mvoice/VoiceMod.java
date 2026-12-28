package mvoice;

import arc.Core;
import arc.Events;
import arc.func.Cons;
import arc.struct.ObjectMap;
import arc.util.Log;
import arc.util.Reflect;
import mindustry.Vars;
import mindustry.game.EventType;
import mindustry.mod.Mod;
import mindustry.net.Packets;
import mvoice.audio.AudioEngine;
import mvoice.audio.AudioIO;
import mvoice.net.HostTransport;

public class VoiceMod extends Mod {
    private AudioEngine engine;
    private Session session;
    private Options options;

    @Override
    public void init() {
        Events.on(EventType.PlayerLeave.class, e -> HostTransport.left(e.player.id));
        AudioIO io = Vars.headless || Vars.mobile ? null : AudioIO.create(Vars.dataDirectory.child("mvoice").file());
        if (io == null) {
            // выделенный сервер или устройство без звука: только пересылаем чужие голоса
            HostTransport.register(null, null);
            if (!Vars.headless) Log.warn("[MVoice] audio is not supported on this device");
            return;
        }

        Config.defaults();
        engine = new AudioEngine(io);
        session = new Session(engine);
        options = new Options(session);
        HostTransport.register(session::fromHost, session::hostHasMod);

        Events.on(EventType.ClientServerConnectEvent.class, e -> session.connecting(e.ip, e.port));
        hookConnect();
        Events.on(EventType.WorldLoadEvent.class, e -> session.worldLoaded());
        Events.on(EventType.ClientLoadEvent.class, e -> {
            options.build();
            Hud hud = new Hud(session, options);
            hud.build();
            Events.run(EventType.Trigger.draw, hud::drawWorld);
            Events.run(EventType.Trigger.update, this::update);
        });
    }

    /** У игры один обработчик подключения, встаём перед ним. */
    private void hookConnect() {
        try {
            ObjectMap<Class<?>, Cons<Object>> listeners = Reflect.get(Vars.net, "clientListeners");
            Cons<Object> game = listeners.get(Packets.Connect.class);
            listeners.put(Packets.Connect.class, packet -> {
                session.connected(((Packets.Connect) packet).addressTCP);
                if (game != null) game.get(packet);
            });
        } catch (Throwable t) {
            Log.err("[MVoice] connect hook", t);
        }
    }

    private void update() {
        session.update();
        boolean testing = session.test != null, live = session.live() || testing;

        boolean muted = Core.settings.getBool(Config.muted);
        engine.micDevice = Core.settings.getString(Config.micDevice);
        engine.outDevice = Core.settings.getString(Config.outDevice);
        engine.byVoice = !testing && !muted && Core.settings.getBool(Config.byVoice);
        engine.denoise = Core.settings.getBool(Config.denoise);
        engine.threshold = Core.settings.getInt(Config.threshold) / 100f;
        engine.micGain = Core.settings.getInt(Config.mic) / 100f;
        engine.quietBelow = Core.settings.getInt(Config.quiet);
        engine.volume = Core.settings.getInt(Config.volume) / 100f;
        engine.pushToTalk = testing || !muted && !Core.scene.hasField() && Core.input.keyDown(Config.key());
        // выключенный микрофон закрываем совсем, а не просто не отправляем звук
        engine.capture = testing || live && !muted || options.metering();
        engine.playback = live;

        if (session.live() && !Core.settings.getBool(Config.hinted)) {
            Core.settings.put(Config.hinted, true);
            Vars.ui.hudfrag.showToast(Core.atlas.drawable("voice-chat-mic"), Core.bundle.format("mvoice.hint", Config.keyName()));
        }
    }
}
