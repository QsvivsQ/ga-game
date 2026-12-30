import com.towerbot.BotEngine;
import com.towerbot.Detector;

import java.util.Random;

/**
 * Синтетическая модель игры с телефона пользователя (запись 19:30, экран 1080x2400):
 *  - скорость блока постоянная ~300 px/s (в пересчёте на 1080);
 *  - каждый следующий блок уже предыдущего на 42 px (башня сужается);
 *  - допуск «идеального» попадания ~1.54% ширины блока (5.75 px при ширине 374 на 720);
 *  - трек с разворотами закреплён на экране: 220 .. 887 px, спавн с края;
 *  - падение 220 мс, тап регистрируется через lagMs + джиттер, квантование по кадрам 60 Гц.
 */
public class SimPyramid {

    static final double DT = 1000.0 / 60.0;
    static final int W = 1080, H = 2400;
    static final double W0 = 561.0;
    static final double DW = 42.0;
    static final double V = 300.0;
    static final double XLO = 220.0, XHI = 887.0;
    static final double FALL_MS = 220.0;
    static final double GAP = 100.0;
    static final double TOL_FRAC = 0.0154;
    static final double ASYM = Double.parseDouble(System.getProperty("asym", "0"));
    static final int MAX_BLOCKS = 14;   // до ширины ~ 561-14*42 = -27 -> ограничим по ширине

    public static void main(String[] args) {
        double[] lags = {0, 75, 150, 250};
        for (double lag : lags) {
            for (int seed = 1; seed <= 3; seed++) {
                run(String.format("lag=%3.0f seed=%d", lag, seed), seed, lag, 0f);
            }
            run(String.format("lag=%3.0f seed=1 delta0=+40", lag), 1, lag, 40f);
        }
    }

    static void run(String label, int seed, double lagMs, float delta0) {
        Random rnd = new Random(seed);
        BotEngine bot = new BotEngine();
        bot.deltaMs = delta0;
        BotEngine.Action act = new BotEngine.Action();
        Detector.Block hover = new Detector.Block();
        Detector.Block tower = new Detector.Block();
        Detector.Block[] blocks = {hover, tower};

        double tx = 540.0, wTop = W0;        // башня: центр и ширина верхнего блока
        double wBlock = W0;                  // ширина текущего летящего блока (по замыслу игры)
        int k = 0, cuts = 0, perfect = 0, misses = 0, taps = 0;
        double maxOff = 0, sumAbsOff = 0, lastOff = 0;
        StringBuilder hist = new StringBuilder();

        double bx = XLO, dir = 1;
        boolean moving = false, falling = false;
        double spawnAt = 0, landAt = 0, fallX = 0;
        double pendOffset = 0;
        double tReg = -1;
        boolean started = false;

        int maxFrames = 60 * 60 * 60;
        for (int n = 1; n <= maxFrames; n++) {
            double t = n * DT;
            if (wBlock < 20) break;
            // новый блок вылетает после приземления
            if (!moving && !falling && t >= spawnAt) {
                if (!started) {
                    started = true;
                    dir = 1;
                    bx = XLO;
                } else {
                    dir = -dir;
                    bx = dir > 0 ? XLO : XHI;
                }
                moving = true;
            }
            if (moving) {
                bx += dir * V * DT / 1000.0;
                if (dir > 0 && bx >= XHI) { bx = XHI; dir = -1; }
                if (dir < 0 && bx <= XLO) { bx = XLO; dir = 1; }
            }
            // тап зарегистрирован: блок начинает падать
            if (tReg >= 0 && tReg <= t + 1e-9) {
                pendOffset = bx - tx;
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
                double tol = TOL_FRAC * wBlock;
                lastOff = offset;
                maxOff = Math.max(maxOff, Math.abs(offset));
                sumAbsOff += Math.abs(offset);
                hist.append(String.format("%+.1f ", offset));
                if (Math.abs(offset) > wBlock / 2.0) {
                    misses++;
                    break;
                }
                // центр всегда сдвигается на offset/2, ширина верхнего блока уменьшается на |offset|
                tx += offset / 2.0;
                wTop = wBlock - Math.abs(offset);
                if (Math.abs(offset) <= tol) {
                    perfect++;
                } else {
                    cuts++;
                }
                k++;
                wBlock = wBlock - DW;
                spawnAt = t;
            }

            // верхний блок башни
            int tw = (int) Math.round(wTop);
            int tx0 = (int) Math.round(tx - wTop / 2.0);
            tower.x0 = tx0; tower.x1 = tx0 + tw - 1;
            tower.y0 = 1500; tower.y1 = 1500 + (int) Math.max(30, wTop * 0.55);
            tower.fill = 0.56f;
            tower.clipped = false;
            tower.cx = tower.x0 + tw * 0.5f;

            if (moving || falling) {
                int hw = (int) Math.round(wBlock);
                int hx0 = (int) Math.round((moving ? bx : fallX) - wBlock / 2.0);
                hover.x0 = hx0; hover.x1 = hx0 + hw - 1;
                int hh = (int) Math.max(30, wBlock * 0.55);
                hover.y1 = tower.y0 - (int) GAP + (falling ? 110 : 0);
                hover.y0 = hover.y1 - hh + 1;
                hover.fill = 0.57f;
                hover.clipped = (hover.x0 <= 0 || hover.x1 >= W - 1);
                hover.cx = hover.x0 + hw * 0.5f;

                bot.onFrame(0L, Math.round(t), blocks, 2, W, H, act);
                if (act.tap && moving) {
                    taps++;
                    double jit = (rnd.nextDouble() * 4 - 2);
                    double treg = act.tapStartUptime + lagMs + jit + (dir > 0 ? ASYM : -ASYM);
                    long nReg = (long) Math.ceil((treg - 1e-9) / DT);
                    tReg = Math.max(t, nReg * DT);
                }
            } else {
                blocks[0] = tower;
                bot.onFrame(0L, Math.round(t), blocks, 1, W, H, act);
                blocks[0] = hover;
            }
        }
        System.out.printf("%-26s k=%2d perfect=%2d cuts=%2d miss=%d taps=%2d max|off|=%5.1f mean=%5.1f delta=%+6.1f  off: %s%n",
                label, k, perfect, cuts, misses, taps, maxOff,
                sumAbsOff / Math.max(1, k), bot.deltaMs, hist.toString().trim());
    }
}
