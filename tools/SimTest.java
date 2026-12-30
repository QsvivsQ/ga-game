import com.towerbot.BotEngine;
import com.towerbot.Detector;

import java.util.Random;

/**
 * Сквозной тест настоящего BotEngine на синтетической игре с механикой, снятой с видео:
 * допуск 5.75 px, срез w -= |offset|, скорость 158 + 3.5*k px/s (с потолком vmax),
 * квантование тапа по кадрам 60 Гц, случайная фаза спавна, джиттер ±2 мс,
 * падение блока 220 мс, затем приземление и сразу вылет нового блока (как в игре).
 *
 * lagMs — задержка ввода (тап, отправленный на T, игра видит в T + lagMs).
 */
public class SimTest {

    static final double DT = 1000.0 / 60.0;
    static final double TOL = 5.75;
    static final double W0 = 374.0;
    static final double AMP = 210.0;
    static final int W = 720, H = 1600;
    static final double FALL_MS = 220.0;
    static final double GAP = 80.0;

    public static void main(String[] args) {
        double[] vmaxes = {350, 400, 500, 1e9};
        String[] names = {"потолок 350 px/s", "потолок 400 px/s", "потолок 500 px/s", "без потолка"};
        System.out.println("--- задержки ввода нет (lag=0) ---");
        for (int i = 0; i < vmaxes.length; i++) {
            for (int seed = 1; seed <= 2; seed++) {
                run(names[i] + ", seed=" + seed, seed, vmaxes[i], 0f, 0f);
            }
        }
        double[] lags = {75, 150, 250, 350};
        for (double lag : lags) {
            System.out.printf("--- задержка ввода %.0f мс (потолок 500) ---%n", lag);
            for (int seed = 1; seed <= 2; seed++) {
                run(String.format("lag=%.0f, seed=%d", lag, seed), seed, 500, 0f, lag);
            }
            run(String.format("lag=%.0f, delta0=+40", lag), 1, 500, 40f, lag);
        }
    }

    static void run(String label, int seed, double vmax, float delta0, double lagMs) {
        Random rnd = new Random(seed);
        BotEngine bot = new BotEngine();
        bot.deltaMs = delta0;
        BotEngine.Action act = new BotEngine.Action();
        Detector.Block hover = new Detector.Block();
        Detector.Block tower = new Detector.Block();
        Detector.Block[] blocks = {hover, tower};

        double tx = 360.0, w = W0;
        int k = 0, cuts = 0, perfect = 0, misses = 0, taps = 0, farCuts = 0;
        double maxOff = 0, sumAbsOff = 0;

        double bx = 0, dir = 1;
        boolean moving = false, falling = false;
        double spawnAt = 0, landAt = 0, fallX = 0;
        double pendOffset = 0;
        double tReg = -1, bxReg = 0;

        int maxFrames = 60 * 60 * 60 * 3;   // 3 часа игрового времени
        for (int n = 1; n <= maxFrames && k < 999; n++) {
            double t = n * DT;
            double v = Math.min(158.0 + 3.5 * k, vmax);

            // новый блок вылетает после приземления
            if (!moving && !falling && t >= spawnAt) {
                moving = true;
                dir = -dir;
                bx = tx + dir * (AMP + (rnd.nextDouble() * 50 - 25));
            }
            if (moving) {
                bx += dir * v * DT / 1000.0;
                if (dir > 0 && bx >= tx + AMP) { bx = tx + AMP; dir = -1; }
                if (dir < 0 && bx <= tx - AMP) { bx = tx - AMP; dir = 1; }
            }
            // тап зарегистрирован: блок начинает падать
            if (tReg >= 0 && tReg <= t + 1e-9) {
                pendOffset = bx - tx;   // позиция блока в момент, когда игра зарегистрировала тап
                falling = true;
                moving = false;
                landAt = t + FALL_MS;
                fallX = bx;
                tReg = -1;
            }
            // приземление
            if (falling && t >= landAt) {
                falling = false;
                double offset = pendOffset;
                maxOff = Math.max(maxOff, Math.abs(offset));
                sumAbsOff += Math.abs(offset);
                // Механика игры (проверена по записи 00:51): новый верхний блок — это пересечение
                // старого блока и блока в точке остановки, поэтому центр всегда сдвигается на
                // offset/2, а ширина уменьшается на |offset|; «идеальным» считается |offset| <= TOL.
                if (Math.abs(offset) > w / 2.0) { misses++; break; }
                tx += offset / 2.0;
                w -= Math.abs(offset);
                if (Math.abs(offset) <= TOL) {
                    perfect++;
                } else {
                    cuts++;
                    if (Math.abs(offset) > TOL * 8) farCuts++;
                }
                k++;
                spawnAt = t;   // новый блок вылетает сразу в этом же кадре
            }

            // верхний блок башни виден всегда
            int tw = (int) Math.round(w);
            int tx0 = (int) Math.round(tx - w / 2.0);
            tower.x0 = tx0; tower.x1 = tx0 + tw - 1;
            tower.y0 = 1020; tower.y1 = 1020 + (int) Math.max(8, w * 0.44);
            tower.fill = 0.45f;
            tower.clipped = false;
            tower.cx = tower.x0 + tw * 0.5f;

            // кадр для бота
            if (moving || falling) {
                int hw = (int) Math.round(w);
                int hx0 = (int) Math.round((moving ? bx : fallX) - w / 2.0);
                hover.x0 = hx0; hover.x1 = hx0 + hw - 1;
                int hh = (int) Math.max(8, w * 0.44);
                hover.y1 = 1020 - (int) GAP + (falling ? 100 : 0);
                hover.y0 = hover.y1 - hh + 1;
                hover.fill = 0.55f;
                hover.clipped = (hover.x0 <= 0 || hover.x1 >= W - 1);
                hover.cx = hover.x0 + hw * 0.5f;

                bot.onFrame(0L, Math.round(t), blocks, 2, W, H, act);
                if (act.tap && moving) {
                    taps++;
                    double jit = (rnd.nextDouble() * 4 - 2);
                    double treg = act.tapStartUptime + lagMs + jit;
                    long nReg = (long) Math.ceil((treg - 1e-9) / DT);
                    tReg = nReg * DT;
                    bxReg = bx + dir * v * (tReg - t) / 1000.0;
                    if (tReg < t) tReg = t;   // уже наступило
                }
            } else {
                blocks[0] = tower;
                bot.onFrame(0L, Math.round(t), blocks, 1, W, H, act);
                blocks[0] = hover;
            }
        }
        System.out.printf("%-30s k=%4d w=%6.1f cuts=%3d far=%2d perfect=%4d misses=%d taps=%4d "
                        + "max|off|=%6.2f mean|off|=%6.2f delta=%+6.1f%n",
                label, k, w, cuts, farCuts, perfect, misses, taps, maxOff,
                sumAbsOff / Math.max(1, cuts + perfect), bot.deltaMs);
    }
}
