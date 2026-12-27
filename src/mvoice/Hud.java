package mvoice;

import arc.Core;
import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.TextureRegion;
import arc.scene.event.Touchable;
import arc.scene.ui.Image;
import arc.scene.ui.ImageButton;
import arc.scene.ui.Tooltip;
import arc.scene.ui.layout.Table;
import arc.struct.Seq;
import mindustry.Vars;
import mindustry.gen.Icon;
import mindustry.gen.Player;
import mindustry.graphics.Layer;
import mindustry.graphics.Pal;
import mindustry.ui.Styles;
import mvoice.audio.AudioEngine;
import mvoice.net.HostTransport;

import java.util.List;

/** Значок микрофона у левого края и под ним те, кто сейчас говорит. */
final class Hud {
    private final Session session;
    private final Options options;
    private final AudioEngine engine;
    private final Seq<String> shown = new Seq<>(), now = new Seq<>();

    Hud(Session session, Options options) {
        this.session = session;
        this.options = options;
        engine = session.engine;
    }

    void build() {
        Vars.ui.hudGroup.fill(t -> {
            t.name = "mvoice";
            t.left().marginBottom(150f); // выше чата
            t.visible(() -> session.mode != Session.Mode.off && Vars.ui.hudfrag.shown && !Vars.ui.minimapfrag.shown());

            Table top = t.table().left().get();
            ImageButton mic = top.button(Core.atlas.drawable("voice-chat-mic"), Styles.emptyi, 32f, () ->
                    Core.settings.put(Config.muted, !Core.settings.getBool(Config.muted))).size(44f).left().get();
            mic.update(() -> {
                boolean off = !session.live() || Core.settings.getBool(Config.muted) || engine.micError != null;
                mic.getStyle().imageUp = Core.atlas.drawable(off ? "voice-chat-mic-off" : "voice-chat-mic");
                mic.getStyle().imageUpColor = mic.getStyle().imageOverColor = !session.live() ? Color.gray : off ? Color.scarlet : engine.transmitting ? Pal.accent : Color.lightGray;
            });
            mic.addListener(new Tooltip(tip -> {
                tip.background(Styles.black6).margin(6f).label(this::status).left();
                tip.update(tip::pack); // текст меняется, пока подсказка открыта
            }));
            top.label(this::listeners).style(Styles.outlineLabel).padLeft(4f).touchable(Touchable.disabled);
            t.row();
            t.table(Styles.black3, row -> {
                channel(row, "@mvoice.public", false);
                channel(row, "@mvoice.private", true);
                row.button(Icon.playersSmall, Styles.emptyi, options::showPlayers).size(36f, 32f).tooltip("@mvoice.players");
            }).left().row();

            t.add(new Meter(engine)).size(184f, 8f).left().padTop(2f).padBottom(2f).visible(() -> engine.capture && engine.micError == null).row();

            Table names = t.table().left().get();
            names.touchable = Touchable.disabled;
            names.update(() -> {
                now.clear();
                for (String key : engine.speakers()) if (engine.audible(key)) now.add(key);
                now.sort();
                if (now.equals(shown)) return;
                shown.set(now);
                names.clearChildren();
                for (String key : shown) {
                    Player p = session.player(key);
                    if (p == null) continue;
                    names.table(Styles.black3, row -> {
                        row.left().margin(4f);
                        row.add(new Image(Core.atlas.drawable("voice-chat-sound"))).size(20f).color(Pal.accent).padRight(6f);
                        row.add(p.name, Styles.outlineLabel).maxWidth(200f).ellipsis(true);
                    }).left().padBottom(2f).row();
                }
            });
        });
    }

    /** Микрофон над юнитами тех, кто сейчас говорит. */
    void drawWorld() {
        if (!session.live()) return;
        if (engine.transmitting) drawMic(Vars.player);
        for (String key : engine.speakers()) if (engine.audible(key)) drawMic(session.player(key));
    }

    private static void drawMic(Player p) {
        if (p == null || p.dead() || p.unit() == null) return;
        // противника в тумане значок выдавать не должен
        if (p.unit().inFogTo(Vars.player.team())) return;
        TextureRegion icon = Core.atlas.find("voice-chat-mic");
        float x = p.unit().x, y = p.unit().y + 11f + 12f, size = 10f;
        Draw.z(Layer.playerName + 0.1f);
        Draw.color(Color.black, 0.8f);
        Draw.rect(icon, x + 0.6f, y - 0.6f, size, size);
        Draw.color(Pal.accent);
        Draw.rect(icon, x, y, size, size);
        Draw.reset();
    }

    /** Сколько человек слышит: главное, что надо знать, если никто не отвечает. */
    private String listeners() {
        if (engine.micError != null) return "[scarlet]" + Core.bundle.get("mvoice.nomic");
        if (engine.micSilent()) return "[scarlet]" + Core.bundle.get("mvoice.silent.short");
        if (session.mode == Session.Mode.asking) return "[lightgray]" + Core.bundle.get("mvoice.asking");
        if (session.mode == Session.Mode.noCode) return "[lightgray]" + Core.bundle.get("mvoice.needcode");
        if (session.mode == Session.Mode.viaHost) return "";
        if (session.link != null && session.link.offline()) return "[scarlet]" + Core.bundle.get("mvoice.noserver");
        int n = session.mode == Session.Mode.hosting ? HostTransport.listenerCount() : session.link == null ? 0 : session.link.connected();
        return n == 0 ? "[lightgray]" + Core.bundle.get("mvoice.nobody") : Core.bundle.format("mvoice.listeners", n);
    }

    private void channel(Table row, String text, boolean isPrivate) {
        row.button(text, Styles.flatTogglet, () -> {
            Core.settings.put(Config.isPrivate, isPrivate);
            if (isPrivate && Config.code().isEmpty()) options.showCode();
        }).size(92f, 32f).checked(b -> Core.settings.getBool(Config.isPrivate) == isPrivate)
                .tooltip(isPrivate ? "@mvoice.private.tip" : "@mvoice.public.about");
    }

    /** Текст подсказки при наведении на микрофон. */
    private String status() {
        if (session.mode == Session.Mode.noCode) return Core.bundle.get("mvoice.nocode");
        if (session.mode == Session.Mode.asking) return Core.bundle.get("mvoice.asking");
        StringBuilder s = new StringBuilder();
        if (engine.micError != null) s.append("[scarlet]").append(Core.bundle.get("mvoice.nomic")).append("[]\n");
        else if (engine.micSilent()) s.append("[scarlet]").append(Core.bundle.get("mvoice.silent")).append("[]\n");
        if (engine.outError != null) s.append("[scarlet]").append(Core.bundle.get("mvoice.nosound")).append("[]\n");
        if (session.mode == Session.Mode.hosting) {
            int n = HostTransport.listenerCount();
            s.append(n == 0 ? Core.bundle.get("mvoice.host.none") : Core.bundle.format("mvoice.host", n));
        } else if (session.mode == Session.Mode.viaHost) {
            s.append(Core.bundle.get("mvoice.viahost"));
        } else if (session.link != null) {
            String kind = session.mode == Session.Mode.relay ? "mvoice.relay" : "mvoice.direct";
            int n = session.link.connected();
            List<String> failed = session.link.unreachable();
            if (session.link.offline()) s.append(Core.bundle.get("mvoice.offline"));
            else if (n == 0 && failed.isEmpty()) s.append(Core.bundle.get(kind + ".none"));
            else s.append(Core.bundle.format(kind, n));
            if (!failed.isEmpty()) s.append('\n').append(Core.bundle.format("mvoice.direct.failed", String.join(", ", failed)));
        }
        s.append("\n[lightgray]");
        if (Core.settings.getBool(Config.muted)) s.append(Core.bundle.get("mvoice.unmute"));
        else s.append(Core.settings.getBool(Config.byVoice) ? Core.bundle.get("mvoice.mute")
                : Core.bundle.format("mvoice.hold", Config.keyName())).append('\n').append(Core.bundle.get("mvoice.click"));
        return s.toString();
    }
}
