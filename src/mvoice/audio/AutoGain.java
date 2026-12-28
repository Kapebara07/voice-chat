package mvoice.audio;

/**
 * Поднимает тихий голос до заданной громкости. Громче порога ничего не меняет.
 * Громкость микрофона учитывается так: всё, что выше 100%, уже считается усилением и уменьшает добавку,
 * а убавленный ниже 100% микрофон остаётся тише ровно настолько, насколько его убавил игрок.
 */
final class AutoGain {
    /** Значение порога, при котором усиление выключено. */
    static final int OFF = -55;
    private static final float MAX_BOOST = 24f;  // дБ, дальше слышно только помехи
    private static final float FLOOR = -65f;     // дБ, тише этого голоса уже нет
    private static final float UP = 1f, DOWN = 3f; // дБ за кадр 20 мс
    private static final int HOLD = 25;          // полсекунды без голоса

    private float voice = Float.NaN; // средняя громкость голоса, дБ
    private float boost;             // дБ
    private int quiet;

    /**
     * @param speech в кадре есть голос
     * @param denoised шум уже убран, поэтому в паузах усиление можно не снимать
     * @return добавка в децибелах для этого кадра
     */
    float next(short[] pcm, float micGain, float threshold, boolean speech, boolean denoised) {
        if (threshold <= OFF || micGain <= 0f) {
            voice = Float.NaN;
            return boost = 0f;
        }
        float raw = db(pcm);
        if (speech && raw > FLOOR) {
            quiet = 0;
            float now = raw + toDb(Math.max(1f, micGain));
            if (Float.isNaN(voice)) voice = now;
            else voice += (now - voice) * (now > voice ? 0.3f : 0.025f);
        } else if (quiet < HOLD) quiet++;

        float want = Float.isNaN(voice) || quiet >= HOLD && !denoised ? 0f : Math.max(0f, Math.min(MAX_BOOST, threshold - voice));
        boost += Math.max(-DOWN, Math.min(UP, want - boost));

        // резкий громкий звук не должен хрипеть из-за добавки
        int peak = 1;
        for (short v : pcm) peak = Math.max(peak, Math.abs((int) v));
        float room = toDb(29000f / (peak * micGain));
        if (boost > room) boost = Math.max(0f, room);
        return boost;
    }

    static float toDb(float ratio) {
        return (float) (20 * Math.log10(ratio));
    }

    static float ratio(float db) {
        return (float) Math.pow(10, db / 20);
    }

    static float db(short[] pcm) {
        double sum = 0;
        for (short v : pcm) sum += (double) v * v;
        return sum == 0 ? -100f : (float) (10 * Math.log10(sum / pcm.length / (32768.0 * 32768.0)));
    }
}
