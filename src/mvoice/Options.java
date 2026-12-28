package mvoice;

import arc.Core;
import arc.graphics.Color;
import arc.input.KeyCode;
import arc.scene.event.InputEvent;
import arc.scene.event.InputListener;
import arc.scene.ui.Dialog;
import arc.scene.ui.TextField;
import arc.scene.ui.layout.Table;
import arc.util.Align;
import arc.util.Log;
import arc.util.Threads;
import arc.util.Time;
import mindustry.Vars;
import mindustry.gen.Groups;
import mindustry.gen.Icon;
import mindustry.gen.Player;
import mindustry.graphics.Pal;
import mindustry.ui.Styles;
import mindustry.ui.dialogs.BaseDialog;
import mindustry.ui.dialogs.SettingsMenuDialog.SettingsTable;
import mindustry.ui.dialogs.SettingsMenuDialog.SettingsTable.Setting;
import mvoice.audio.AudioEngine;
import mvoice.net.Relay;

import java.security.SecureRandom;

/** Раздел в настройках игры. */
final class Options {
    private final Session session;
    private final AudioEngine engine;
    private long meterSeen;

    Options(Session session) {
        this.session = session;
        engine = session.engine;
    }

    void build() {
        Vars.ui.settings.addCategory(Core.bundle.get("mvoice.title"), Core.atlas.drawable("voice-chat-mic"), t -> {
            t.checkPref(Config.enabled, true);
            t.pref(new KeySetting());
            t.checkPref(Config.byVoice, false);
            t.sliderPref(Config.threshold, 60, 10, 95, 5, v -> v + "%");
            t.pref(new DeviceSetting(Config.micDevice, true));
            t.pref(new DeviceSetting(Config.outDevice, false));
            t.checkPref(Config.denoise, true);
            t.sliderPref(Config.mic, 100, 0, 300, 10, v -> v + "%");
            t.sliderPref(Config.quiet, -30, -55, -15, 5, v -> v <= -55 ? Core.bundle.get("mvoice.off") : Core.bundle.format("mvoice.db", v));
            t.pref(new MeterSetting());
            t.pref(new TestSetting());
            t.sliderPref(Config.volume, 100, 0, 200, 10, v -> v + "%");
            t.sliderPref(Config.range, 0, 0, 200, 10, v -> v == 0 ? Core.bundle.get("mvoice.everywhere") : Core.bundle.format("mvoice.blocks", v));
            t.pref(new CodeSetting());
        });
    }

    /** Кого не слышать и кому не давать слышать себя. */
    void showPlayers() {
        BaseDialog d = new BaseDialog("@mvoice.players");
        Table list = new Table();
        Runnable[] fill = {null};
        fill[0] = () -> {
            list.clearChildren();
            for (Player p : Groups.player) {
                if (p.isLocal()) continue;
                String name = Session.plain(p);
                list.table(Styles.black3, row -> {
                    row.margin(6f).left();
                    row.add(p.name, Styles.outlineLabel).ellipsis(true).width(190f).left();
                    toggle(row, "@mvoice.ignore", Config.ignored, name);
                    toggle(row, "@mvoice.block", Config.blocked, name);
                }).growX().padBottom(4f).row();
            }
            if (!list.hasChildren()) list.add("@mvoice.noplayers").color(Color.lightGray);
        };
        fill[0].run();
        // кто-то зашёл или вышел, пока окно открыто
        int[] count = {Groups.player.size()};
        list.update(() -> {
            if (count[0] == Groups.player.size()) return;
            count[0] = Groups.player.size();
            fill[0].run();
        });
        d.cont.pane(list).width(590f).scrollX(false).row();
        d.cont.label(() -> session.mode == Session.Mode.relay ? Core.bundle.get("mvoice.block.about") : "").color(Color.lightGray).wrap().width(560f).padTop(8f);
        d.addCloseButton();
        d.show();
    }

    private static void toggle(Table row, String text, String list, String name) {
        row.button(text, Styles.flatTogglet, () -> Config.toggle(list, name))
                .checked(b -> Config.names(list).contains(name)).size(180f, 40f).padLeft(4f);
    }

    /** Окно для кода: открывается, если выбрать частный канал без кода. */
    void showCode() {
        BaseDialog d = new BaseDialog("@mvoice.private");
        d.cont.add("@mvoice.private.about").color(Color.lightGray).wrap().width(480f).row();
        d.cont.table(CodeSetting::field).padTop(16f);
        d.addCloseButton();
        d.show();
    }

    /** Открыта проверка микрофона — его надо слушать и вне сервера. */
    boolean metering() {
        return Time.timeSinceMillis(meterSeen) < 300;
    }

    private final class MeterSetting extends Setting {
        MeterSetting() {
            super("mvoice-meter");
        }

        @Override
        public void add(SettingsTable table) {
            table.label(() -> engine.micError != null ? "[scarlet]" + Core.bundle.get("mvoice.nomic")
                    : engine.micSilent() ? "[scarlet]" + Core.bundle.get("mvoice.silent")
                    : engine.boost >= 1f ? "[accent]" + Core.bundle.format("mvoice.boost", Math.round(engine.boost)) : title).left().padTop(6f).row();
            table.add(new Meter(engine) {
                @Override
                public void draw() {
                    meterSeen = Time.millis();
                    super.draw();
                }
            }).fillX().height(24f).left().row();
        }
    }

    private final class DeviceSetting extends Setting {
        private final boolean mic;

        DeviceSetting(String name, boolean mic) {
            super(name);
            this.mic = mic;
        }

        @Override
        public void add(SettingsTable table) {
            table.table(row -> {
                row.left();
                row.add(title).left().padRight(12f);
                row.button(b -> b.label(this::current).color(Pal.accent).ellipsis(true).width(280f).get().setAlignment(Align.center),
                        Styles.defaultb, this::choose).size(310f, 44f);
            }).left().padTop(4f).row();
        }

        private String current() {
            String s = Core.settings.getString(name);
            return s.isEmpty() ? Core.bundle.get("mvoice.default") : s.replace("[", "[[");
        }

        private void choose() {
            BaseDialog d = new BaseDialog(title);
            Table list = new Table();
            list.add("@loading");
            d.cont.pane(list).width(520f).scrollX(false);
            d.addCloseButton();
            d.show();
            // опрос устройств небыстрый, игру не тормозим
            Threads.daemon(() -> {
                String[] names = engine.devices(mic);
                Core.app.post(() -> {
                    list.clearChildren();
                    item(d, list, "");
                    for (String s : names) item(d, list, s);
                });
            });
        }

        private void item(BaseDialog d, Table list, String device) {
            list.button(device.isEmpty() ? Core.bundle.get("mvoice.default") : device.replace("[", "[["), Styles.flatTogglet, () -> {
                Core.settings.put(name, device);
                d.hide();
            }).checked(b -> Core.settings.getString(name).equals(device)).size(500f, 48f).padBottom(4f).row();
        }
    }

    private final class TestSetting extends Setting {
        TestSetting() {
            super("mvoice-test");
        }

        @Override
        public void add(SettingsTable table) {
            table.button(title, Styles.defaultt, Options.this::showTest).size(260f, 44f).left().padTop(6f).row();
        }
    }

    /** Проверка всей цепочки: микрофон, сервер, обратно. Слышно себя так, как услышат другие. */
    private void showTest() {
        boolean[] heardMic = {false};
        Relay relay = Relay.test(engine::receive);
        session.startTest(relay, relay::send);

        BaseDialog d = new BaseDialog("@setting.mvoice-test.name");
        d.cont.defaults().left().pad(4f);
        d.cont.add("@mvoice.test.about").wrap().width(480f).padBottom(16f).row();
        d.cont.label(() -> {
            if (engine.level > 0.3f) heardMic[0] = true;
            return line("mvoice.test.mic", engine.micError != null ? "[scarlet]" + Core.bundle.get("mvoice.nomic")
                    : engine.micSilent() ? "[scarlet]" + Core.bundle.get("mvoice.silent") : heardMic[0] ? "[green]" + Core.bundle.get("mvoice.test.ok") : "[lightgray]" + Core.bundle.get("mvoice.test.say"));
        }).row();
        d.cont.label(() -> line("mvoice.test.server", relay.server() != null ? "[green]" + relay.server()
                : relay.offline() ? "[scarlet]" + Core.bundle.get("mvoice.noserver") : "[lightgray]" + Core.bundle.get("mvoice.asking"))).row();
        d.cont.label(() -> line("mvoice.test.back", relay.delay() < 0 ? "[lightgray]" + Core.bundle.get("mvoice.test.wait")
                : (relay.loss() < 10 ? "[green]" : "[scarlet]") + Core.bundle.format("mvoice.test.delay", relay.delay(), relay.loss()))).row();
        d.cont.add(new Meter(engine)).size(480f, 28f).padTop(12f);
        d.hidden(() -> {
            Log.info("[MVoice] voice test: mic \"@\" heard=@ peak=@ error=@; @", engine.micDevice, heardMic[0], engine.peak, engine.micError, relay.report());
            session.stopTest();
        });
        d.addCloseButton();
        d.buttons.button("@mvoice.beep", Icon.play, engine::beep).size(210f, 64f);
        d.show();
    }

    private static String line(String key, String value) {
        return Core.bundle.get(key) + ": " + value;
    }

    private static final class CodeSetting extends Setting {
        private static final String ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"; // без похожих знаков

        CodeSetting() {
            super(Config.code);
        }

        @Override
        public void add(SettingsTable table) {
            table.table(row -> {
                row.left();
                row.add(title).left().padRight(12f);
                field(row);
            }).left().padTop(4f).row();
            table.add("@mvoice.private.about").color(Color.lightGray).wrap().width(480f).left().padTop(4f).row();
        }

        static void field(Table row) {
            TextField field = row.field(Core.settings.getString(Config.code), s -> Core.settings.put(Config.code, s.trim()))
                    .width(190f).maxTextLength(64).valid(s -> s.trim().isEmpty() || s.trim().length() >= Config.CODE_LENGTH).get();
            // код могли поменять в другом окне
            field.update(() -> {
                String saved = Core.settings.getString(Config.code);
                if (!field.hasKeyboard() && !field.getText().equals(saved)) field.setText(saved);
            });
            row.button("@mvoice.newcode", Styles.defaultt, () -> {
                SecureRandom r = new SecureRandom();
                StringBuilder s = new StringBuilder();
                for (int i = 0; i < 12; i++) s.append(ALPHABET.charAt(r.nextInt(ALPHABET.length())));
                Core.settings.put(Config.code, s.toString());
                field.setText(s.toString());
                Core.app.setClipboardText(s.toString());
                Vars.ui.showInfoFade("@mvoice.copied");
            }).size(130f, 44f).padLeft(8f);
        }
    }

    private static final class KeySetting extends Setting {
        KeySetting() {
            super(Config.key);
        }

        @Override
        public void add(SettingsTable table) {
            table.table(row -> {
                row.left();
                row.add(title).left().padRight(12f);
                row.button(b -> b.label(() -> Config.keyName()).color(Pal.accent), Styles.defaultb, KeySetting.this::choose).size(150f, 44f);
            }).left().padTop(4f).row();
        }

        private void choose() {
            Dialog d = new Dialog(title);
            d.title.setAlignment(Align.center);
            d.titleTable.getCells().first().pad(4);
            d.cont.add("@keybind.press").pad(40f);
            d.buttons.button("@back", Icon.left, d::hide).size(210f, 64f).get().addListener(new InputListener() {
                @Override
                public boolean touchDown(InputEvent e, float x, float y, int pointer, KeyCode button) {
                    e.cancel();
                    return true;
                }
            });
            d.addListener(new InputListener() {
                @Override
                public boolean touchDown(InputEvent e, float x, float y, int pointer, KeyCode button) {
                    // левая и правая кнопки мыши заняты стройкой и стрельбой
                    if (button == KeyCode.mouseLeft || button == KeyCode.mouseRight) return false;
                    set(button);
                    return false;
                }

                @Override
                public boolean keyDown(InputEvent e, KeyCode k) {
                    if (k == KeyCode.escape || k == KeyCode.unknown) d.hide();
                    else set(k);
                    return true;
                }

                private void set(KeyCode k) {
                    Core.settings.put(Config.key, k.name());
                    d.hide();
                }
            });
            d.show();
        }
    }
}
