import com.towerbot.BotEngine;
import com.towerbot.Detector;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.util.List;

/** Сырой трек детекций: frame,tMs,hx0,hx1,hy0,hy1,hcx,tx0,tx1,ty0,ty1,tcx,n */
public class Probe {
    public static void main(String[] args) throws Exception {
        int W = Integer.parseInt(args[0]);
        int H = Integer.parseInt(args[1]);
        List<String> ptsLines = Files.readAllLines(new File(args[2]).toPath());
        PrintWriter out = new PrintWriter(new FileWriter(args[3]));
        Detector det = new Detector(W, H);
        int frameBytes = W * H * 4;
        byte[] buf = new byte[frameBytes];
        DataInputStream in = new DataInputStream(new BufferedInputStream(System.in, 1 << 20));
        int idx = 0;
        long tot = 0;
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
            tot += System.nanoTime() - d0;
            Detector.Block h = null, t = null;
            for (int i = 0; i < n; i++) {
                Detector.Block b = det.get(i);
                if (!BotEngine.isBlockShape(b, W)) continue;
                if (h == null) h = b;
                else if (t == null && b.y0 <= h.y1 + 0.12f * H) t = b;
            }
            out.printf("%d,%d,%s,%s,%d%n", idx, tMs,
                    h == null ? " -1,-1,-1,-1,0" : h.x0 + "," + h.x1 + "," + h.y0 + "," + h.y1 + "," + String.format("%.2f", h.cx),
                    t == null ? "-1,-1,-1,-1,0" : t.x0 + "," + t.x1 + "," + t.y0 + "," + t.y1 + "," + String.format("%.2f", t.cx),
                    n);
            idx++;
        }
        out.close();
        System.out.printf("frames=%d avgDetect=%.2fms%n", idx, tot / 1e6 / Math.max(1, idx));
    }
}
