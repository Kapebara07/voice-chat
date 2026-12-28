package mvoice;

import arc.Core;
import arc.input.KeyCode;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

import static arc.Core.settings;

/** Настройки мода. Читаются напрямую, поэтому кнопка «Сбросить» в игре действует сразу. */
final class Config {
    static final String enabled = "mvoice-enabled", muted = "mvoice-muted", key = "mvoice-ptt", byVoice = "mvoice-vad",
            threshold = "mvoice-vadthr", denoise = "mvoice-denoise", mic = "mvoice-micgain", quiet = "mvoice-quiet", volume = "mvoice-volume",
            range = "mvoice-range", code = "mvoice-code", isPrivate = "mvoice-private", hinted = "mvoice-hinted", micDevice = "mvoice-micdevice", outDevice = "mvoice-outdevice",
            /* ники через перевод строки: кого не слышу я и кому не слышно меня */
            ignored = "mvoice-ignored", blocked = "mvoice-blocked";

    static final int CODE_LENGTH = 8;

    static void defaults() {
        settings.defaults(enabled, true, muted, false, key, KeyCode.backtick.name(), byVoice, false, threshold, 60,
                denoise, true, mic, 100, quiet, -30, volume, 100, range, 0, code, "", isPrivate, false, hinted, false, micDevice, "", outDevice, "", ignored, "", blocked, "");
    }

    static KeyCode key() {
        try {
            return KeyCode.valueOf(settings.getString(key));
        } catch (Exception e) {
            return KeyCode.backtick;
        }
    }

    static Set<String> names(String list) {
        Set<String> out = new LinkedHashSet<>(Arrays.asList(settings.getString(list).split("\n")));
        out.remove("");
        return out;
    }

    static void toggle(String list, String name) {
        Set<String> s = names(list);
        if (!s.remove(name)) s.add(name);
        settings.put(list, String.join("\n", s));
    }

    /** Общий код друзей или пустая строка, если он не задан или слишком короткий. */
    static String code() {
        String s = settings.getString(code).trim();
        return s.length() < CODE_LENGTH ? "" : s;
    }

    /** Название клавиши для интерфейса: сам знак ` почти не виден. */
    static String keyName() {
        KeyCode k = key();
        return k == KeyCode.backtick ? Core.bundle.get("mvoice.backtick") : k.value;
    }

    private Config() {
    }
}
