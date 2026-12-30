import com.towerbot.Detector;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.util.List;

/** все компоненты: frame,tMs,n, затем по каждой: x0,x1,y0,y1,cx,fill */
public class Dump {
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
            StringBuilder sb = new StringBuilder();
            sb.append(idx).append(',').append(tMs).append(',').append(n);
            for (int i = 0; i < n; i++) {
                Detector.Block b = det.get(i);
                sb.append(',').append(b.x0).append(',').append(b.x1).append(',').append(b.y0).append(',').append(b.y1)
                        .append(',').append(String.format("%.2f", b.cx)).append(',').append(String.format("%.3f", b.fill));
            }
            out.println(sb);
            idx++;
        }
        out.close();
        System.out.printf("frames=%d avgDetect=%.2fms%n", idx, tot / 1e6 / Math.max(1, idx));
    }
}
