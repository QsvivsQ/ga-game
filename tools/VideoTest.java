import com.towerbot.BotEngine;
import com.towerbot.Detector;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.util.List;

/**
 * Прогон ядра (Detector + BotEngine) по реальному видео: кадры RGBA читаются из stdin
 * (ffmpeg -vsync 0 -f rawvideo -pix_fmt rgba), метки времени — из файла pts (секунды).
 *
 * Аргументы: W H ptsFile outTapCsv [deltaMsInit] [traceCsv]
 */
public class VideoTest {
    public static void main(String[] args) throws Exception {
        int W = Integer.parseInt(args[0]);
        int H = Integer.parseInt(args[1]);
        List<String> ptsLines = Files.readAllLines(new File(args[2]).toPath());
        PrintWriter csv = new PrintWriter(new FileWriter(args[3]));
        float deltaInit = args.length > 4 ? Float.parseFloat(args[4]) : 0f;
        PrintWriter trace = args.length > 5 ? new PrintWriter(new FileWriter(args[5])) : null;

        Detector det = new Detector(W, H);
        BotEngine bot = new BotEngine();
        bot.deltaMs = deltaInit;
        // В записи башня меняется от тапов РЕАЛЬНОГО игрока, а не от наших, поэтому
        // автокалибровку здесь выключаем — проверяем «чистое» предсказание момента тапа.
        // Автокалибровка проверяется в SimTest.
        bot.gain = 0f;
        BotEngine.Action act = new BotEngine.Action();

        int frameBytes = W * H * 4;
        byte[] buf = new byte[frameBytes];
        DataInputStream in = new DataInputStream(new BufferedInputStream(System.in, 1 << 20));

        csv.println("event,frame,tMs,T,targetX,lastOffsetPx,lastTimingErrMs,deltaMs,tapX,tapY,detectMs,passes,predictDiffMs");
        if (trace != null) trace.println("frame,tMs,state,T,targetX");

        long detectNsTotal = 0;
        int frames = 0, taps = 0;
        int idx = 0;
        while (true) {
            int off = 0;
            while (off < frameBytes) {
                int r = in.read(buf, off, frameBytes - off);
                if (r < 0) break;
                off += r;
            }
            if (off < frameBytes) break;
            long tMs = Math.round(Double.parseDouble(ptsLines.get(idx).trim()) * 1000.0);

            long d0 = System.nanoTime();
            int n = det.detectRaw(buf);
            long d1 = System.nanoTime();
            detectNsTotal += (d1 - d0);

            Detector.Block[] arr = new Detector.Block[64];
            for (int i = 0; i < n; i++) arr[i] = det.get(i);

            bot.onFrame(0L, tMs, arr, n, W, H, act);
            frames++;

            if (trace != null) {
                trace.printf("%d,%d,%d,%d,%.1f%n", idx, tMs, bot.state, act.tap ? act.tapStartUptime : 0, bot.targetX);
            }

            if (act.tap) {
                taps++;
                csv.printf("tap,%d,%d,%d,%.1f,%d,%.1f,%.2f,%d,%d,%.2f,%d,%.1f%n",
                        idx, tMs, act.tapStartUptime, bot.targetX, bot.lastOffsetPx,
                        bot.lastTimingErrMs, bot.deltaMs, act.tapX, act.tapY, (d1 - d0) / 1e6,
                        bot.lastCrossings, bot.lastPredictDiffMs);
            }
            idx++;
        }
        csv.close();
        if (trace != null) trace.close();
        System.out.printf("frames=%d taps=%d places=%d avgDetect=%.2fms%n",
                frames, taps, bot.placeCount, detectNsTotal / 1e6 / Math.max(1, frames));
    }
}
