import com.towerbot.BotEngine;
import com.towerbot.Detector;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.nio.file.Files;
import java.util.List;

/**
 * Прогон по видео в режиме «тап на первом проходе» (passesBeforeTap=0, maxPasses=0):
 * проверка ведения центра башни. После каждого приземления печатает targetX и lastOffset.
 * Кадры RGBA подаются в stdin так же, как в VideoTest.
 *
 * Аргументы: ptsFile maxPasses deltaMs
 */
public class VideoTowerCheck {
    public static void main(String[] args) throws Exception {
        int W = 720, H = 1600;
        List<String> pts = Files.readAllLines(new File(args[0]).toPath());
        int maxP = Integer.parseInt(args[1]);
        Detector det = new Detector(W, H);
        BotEngine bot = new BotEngine();
        bot.gain = 0f;
                bot.maxBranches = maxP;
        bot.deltaMs = Float.parseFloat(args[2]);
        BotEngine.Action act = new BotEngine.Action();
        byte[] buf = new byte[W * H * 4];
        DataInputStream in = new DataInputStream(new BufferedInputStream(System.in, 1 << 20));
        int idx = 0, lastPlaces = 0;
        while (true) {
            int off = 0;
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r < 0) break;
                off += r;
            }
            if (off < buf.length) break;
            long tMs = Math.round(Double.parseDouble(pts.get(idx).trim()) * 1000.0);
            int n = det.detectRaw(buf);
            Detector.Block[] arr = new Detector.Block[64];
            for (int i = 0; i < n; i++) arr[i] = det.get(i);
            bot.onFrame(0L, tMs, arr, n, W, H, act);
            if (act.tap) {
                System.out.printf("  TAP f=%d t=%d T=%d targetX=%.1f passN=%d%n",
                        idx, tMs, act.tapStartUptime, bot.targetX, bot.passCount);
            }
            if (bot.placeCount != lastPlaces) {
                lastPlaces = bot.placeCount;
                System.out.printf("LAND#%d f=%d t=%d targetX=%.2f lastOffset=%d%n",
                        lastPlaces, idx, tMs, bot.targetX, bot.lastOffsetPx);
            }
            idx++;
        }
    }
}
