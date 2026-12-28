package mvoice;

import arc.graphics.Color;
import arc.graphics.g2d.Draw;
import arc.graphics.g2d.Fill;
import arc.graphics.g2d.Lines;
import arc.math.Mathf;
import arc.scene.Element;
import arc.util.Time;
import mindustry.graphics.Pal;
import mvoice.audio.AudioEngine;

/** Шкала своего голоса. Сплошное услышат другие, заштрихованное убрал шумодав. */
class Meter extends Element {
    private final AudioEngine engine;
    private float clean, raw;

    Meter(AudioEngine engine) {
        this.engine = engine;
    }

    @Override
    public void act(float delta) {
        super.act(delta);
        clean = follow(clean, engine.level);
        raw = Math.max(clean, follow(raw, engine.rawLevel));
    }

    /** Вверх сразу, вниз плавно, иначе шкала мельтешит. */
    private static float follow(float from, float to) {
        return to > from ? Mathf.lerpDelta(from, to, 0.5f) : Math.max(to, from - 0.02f * Time.delta);
    }

    @Override
    public void draw() {
        Draw.color(Color.black, 0.6f * parentAlpha);
        Fill.crect(x, y, width, height);
        float solid = width * clean, all = width * raw;
        Draw.color(open() ? Pal.accent : Color.gray, parentAlpha);
        Fill.crect(x, y, solid, height);

        if (all - solid > 1f) {
            Draw.color(Color.gray, 0.35f * parentAlpha);
            Fill.crect(x + solid, y, all - solid, height);
            Draw.color(Color.lightGray, parentAlpha);
            Lines.stroke(Math.max(1f, height / 12f));
            float left = x + solid, right = x + all, step = Math.max(5f, height / 2.5f);
            // косые линии, обрезанные по краям участка
            for (float s = x - height; s < right; s += step) {
                float x1 = Math.max(s, left), x2 = Math.min(s + height, right);
                if (x2 > x1) Lines.line(x1, y + x1 - s, x2, y + x2 - s);
            }
        }
        // метка громкости, до которой поднимается тихий голос
        if (engine.quietBelow > -55f) {
            Draw.color(Color.white, 0.8f * parentAlpha);
            Fill.crect(x + width * (1f + engine.quietBelow / 60f), y, 2f, height);
        }
        Draw.reset();
    }

    /** Прошёл бы сейчас звук к другим игрокам. */
    private boolean open() {
        return engine.byVoice ? engine.speech >= engine.threshold : engine.transmitting || !engineLive();
    }

    private boolean engineLive() {
        return engine.sink != null;
    }
}
