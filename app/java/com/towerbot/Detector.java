package com.towerbot;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Детектор блоков на кадре экрана (быстрая версия).
 *
 * Игра «Башня» рисует блоки как трёхмерные плитки: сверху кремово-жёлтая «верхняя грань»
 * (параллелограмм), сбоку — оранжевая. Детектор ищет именно кремовые верхние грани:
 * читает пиксели прямо из буфера кадра (без копирования), строит прореженную маску по
 * цвету, находит связные компоненты обходом в ширину и уточняет границы до пикселей.
 *
 * Для каждого блока считаются: bbox (x0,x1,y0,y1), центр масс (cx, cy) — субликсельный,
 * площадь, заполненность (fill = площадь / площадь bbox), признак обрезания краем кадра.
 *
 * Чистая Java: класс не зависит от Android и тестируется на ПК.
 */
public final class Detector {

    /** Найденная кремовая компонента (кандидат в блок). */
    public static final class Block {
        public int x0, x1, y0, y1;   // bbox в пикселях кадра (включительно)
        public float cx, cy;         // центр масс (субликсельный, px кадра)
        public int area;             // площадь, px^2 (оценка)
        public float fill;           // площадь / площадь bbox (0..1)
        public boolean clipped;      // касается левого или правого края кадра
        public int maskArea;         // площадь в клетках маски

        public int width() { return x1 - x0 + 1; }
        public int height() { return y1 - y0 + 1; }
        /** Центр масс по X (субликсельный). */
        public float centerX() { return cx; }

        public void copyFrom(Block o) {
            x0 = o.x0; x1 = o.x1; y0 = o.y0; y1 = o.y1;
            cx = o.cx; cy = o.cy; area = o.area; fill = o.fill;
            clipped = o.clipped; maskArea = o.maskArea;
        }

        @Override
        public String toString() {
            return "Block[" + x0 + ".." + x1 + " x " + y0 + ".." + y1
                    + " w=" + width() + " h=" + height() + " fill=" + String.format("%.2f", fill) + "]";
        }
    }

    private static final int MAX_COMP = 24;
    private static final int MIN_CELLS = 8;       // минимальная площадь компоненты в клетках маски

    public final int width, height, step, mw, mh;
    private final int rowStart, rowEnd;

    private final byte[] mask;       // 1 = кремовый пиксель (в клетке маски)
    private final int[] stack;       // стек для обхода
    private final byte[] raw;        // только для кадра с нестандартным pixelStride

    private final Block[] out = new Block[MAX_COMP];
    private int count;

    // источник пикселей текущего кадра
    private ByteBuffer src;
    private int srcRowStride;
    private int srcPixelStride;
    private boolean srcInt4;         // можно читать пиксель как int (pixelStride == 4)
    private int validRows;

    // временные данные компонент (в координатах маски)
    private final int[] cArea = new int[MAX_COMP];
    private final int[] cX0 = new int[MAX_COMP];
    private final int[] cX1 = new int[MAX_COMP];
    private final int[] cY0 = new int[MAX_COMP];
    private final int[] cY1 = new int[MAX_COMP];
    private final int[] cSx = new int[MAX_COMP];
    private final int[] cSy = new int[MAX_COMP];

    public Detector(int width, int height) {
        this(width, height, 0);
    }

    /**
     * @param targetMaskWidth желаемая ширина маски (0 = по умолчанию: ~360 клеток)
     */
    public Detector(int width, int height, int targetMaskWidth) {
        this.width = width;
        this.height = height;
        int tw = targetMaskWidth > 0 ? targetMaskWidth : 360;
        int s = Math.round(width / (float) tw);
        if (s < 1) s = 1;
        this.step = s;
        this.mw = (width + step - 1) / step;
        this.mh = (height + step - 1) / step;
        // Игровая зона: без статус-бара/счёта сверху и без панели браузера снизу.
        // Верхние грани блоков лежат в 15%..80% высоты (проверено по записям игры).
        this.rowStart = Math.min(mh - 1, (int) (mh * 0.12f));
        this.rowEnd = Math.max(rowStart + 1, Math.min(mh, (int) (mh * 0.82f)));
        this.mask = new byte[mw * mh];
        this.stack = new int[mw * mh];
        this.raw = new byte[width * height * 4];
        for (int i = 0; i < MAX_COMP; i++) out[i] = new Block();
    }

    public int count() { return count; }

    public Block get(int i) { return out[i]; }

    /** Внутренний массив компонент (первые count() элементов актуальны). */
    public Block[] array() { return out; }

    /**
     * Обработать кадр.
     *
     * @param buf         буфер кадра (RGBA_8888)
     * @param rowStride   шаг строки в байтах
     * @param pixelStride шаг пикселя в байтах (обычно 4)
     * @return количество найденных компонент (отсортированы по y0, сверху вниз)
     */
    public int detect(ByteBuffer buf, int rowStride, int pixelStride) {
        int limit = buf.limit();
        if (pixelStride == 4) {
            src = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            srcRowStride = rowStride;
            srcPixelStride = 4;
            srcInt4 = true;
        } else {
            int rowBytes = width * 4;
            for (int y = 0; y < height; y++) {
                int pos = y * rowStride;
                if (pos + rowBytes > limit) {
                    Arrays.fill(raw, y * rowBytes, (y + 1) * rowBytes, (byte) 0);
                    continue;
                }
                buf.position(pos);
                buf.get(raw, y * rowBytes, rowBytes);
            }
            src = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
            srcRowStride = rowBytes;
            srcPixelStride = 4;
            srcInt4 = true;
        }
        validRows = Math.min(height, limit / Math.max(1, srcRowStride));
        if (pixelStride == 4 && validRows <= 0) validRows = height;
        buildMask();
        findComponents();
        return count;
    }

    /** Для тестов: обработать плотный массив RGBA (width*height*4 байт). */
    public int detectRaw(byte[] rgba) {
        src = ByteBuffer.wrap(rgba).order(ByteOrder.LITTLE_ENDIAN);
        srcRowStride = width * 4;
        srcPixelStride = 4;
        srcInt4 = true;
        validRows = Math.min(height, rgba.length / Math.max(1, srcRowStride));
        buildMask();
        findComponents();
        return count;
    }

    // ------------------------------------------------------------------

    /** Кремово-жёлтый цвет верхней грани блока. */
    static boolean isCream(int r, int g, int b) {
        return r >= 195 && g >= 185 && b <= 215 && (r - b) >= 45 && (g - r) >= -40 && (r - g) <= 45;
    }

    private void buildMask() {
        int half = step >> 1;
        boolean i4 = srcInt4;
        ByteBuffer s = src;
        int rs = srcRowStride;
        for (int j = rowStart; j < rowEnd; j++) {
            int mOff = j * mw;
            int y = j * step + half;
            if (y >= height) y = height - 1;
            if (y >= validRows) {
                Arrays.fill(mask, mOff, mOff + mw, (byte) 0);
                continue;
            }
            int rowOff = y * rs;
            if (i4) {
                for (int i = 0, x = half; i < mw; i++, x += step) {
                    if (x >= width) x = width - 1;
                    int v = s.getInt(rowOff + (x << 2));
                    mask[mOff + i] = isCream(v & 0xFF, (v >>> 8) & 0xFF, (v >>> 16) & 0xFF) ? (byte) 1 : (byte) 0;
                }
            } else {
                for (int i = 0, x = half; i < mw; i++, x += step) {
                    if (x >= width) x = width - 1;
                    int p = rowOff + x * srcPixelStride;
                    mask[mOff + i] = isCream(s.get(p) & 0xFF, s.get(p + 1) & 0xFF, s.get(p + 2) & 0xFF)
                            ? (byte) 1 : (byte) 0;
                }
            }
        }
    }

    private void findComponents() {
        count = 0;
        int m = mw;
        int top = rowStart;
        int bottom = rowEnd - 1;
        byte[] mk = mask;
        int[] st = stack;
        for (int j = top; j < rowEnd; j++) {
            int mOff = j * m;
            for (int i = 0; i < m; i++) {
                int idx = mOff + i;
                if (mk[idx] == 0) continue;
                // обход компоненты; клетки «съедаются» (mask = 0), поэтому повторной очистки нет
                int sp = 0;
                st[sp++] = idx;
                mk[idx] = 0;
                int area = 0, x0 = i, x1 = i, y0 = j, y1 = j, sx = 0, sy = 0;
                while (sp > 0) {
                    int c = st[--sp];
                    int cj = c / m;
                    int ci = c - cj * m;
                    area++;
                    sx += ci;
                    sy += cj;
                    if (ci < x0) x0 = ci;
                    if (ci > x1) x1 = ci;
                    if (cj < y0) y0 = cj;
                    if (cj > y1) y1 = cj;
                    if (ci > 0) {
                        int n = c - 1;
                        if (mk[n] == 1) { mk[n] = 0; st[sp++] = n; }
                    }
                    if (ci < m - 1) {
                        int n = c + 1;
                        if (mk[n] == 1) { mk[n] = 0; st[sp++] = n; }
                    }
                    if (cj > top) {
                        int n = c - m;
                        if (mk[n] == 1) { mk[n] = 0; st[sp++] = n; }
                    }
                    if (cj < bottom) {
                        int n = c + m;
                        if (mk[n] == 1) { mk[n] = 0; st[sp++] = n; }
                    }
                }
                if (area < MIN_CELLS) continue;
                if (count >= MAX_COMP) continue;
                int k = count++;
                cArea[k] = area;
                cX0[k] = x0; cX1[k] = x1; cY0[k] = y0; cY1[k] = y1;
                cSx[k] = sx; cSy[k] = sy;
            }
        }
        // уточнение границ до пикселей кадра + субликсельный центр масс
        for (int k = 0; k < count; k++) {
            Block b = out[k];
            int mx0 = cX0[k], mx1 = cX1[k], my0 = cY0[k], my1 = cY1[k];
            int xa = Math.max(0, mx0 * step - step), xb = Math.min(width - 1, mx1 * step + step * 2);
            int ya = Math.max(rowStart * step, my0 * step - step), yb = Math.min(height - 1, my1 * step + step * 2);
            int fx0 = xb, fx1 = xa, fy0 = yb, fy1 = ya;
            boolean any = false;
            for (int x = xa; x <= xb; x++) {
                boolean found = false;
                for (int y = ya; y <= yb; y++) {
                    if (creamAt(x, y)) { found = true; break; }
                }
                if (found) { fx0 = x; any = true; break; }
            }
            if (!any) { fx0 = xa; fx1 = xb; fy0 = ya; fy1 = yb; }
            for (int x = xb; x >= xa; x--) {
                boolean found = false;
                for (int y = ya; y <= yb; y++) {
                    if (creamAt(x, y)) { found = true; break; }
                }
                if (found) { fx1 = x; break; }
            }
            for (int y = ya; y <= yb; y++) {
                boolean found = false;
                for (int x = fx0; x <= fx1; x++) {
                    if (creamAt(x, y)) { found = true; break; }
                }
                if (found) { fy0 = y; break; }
            }
            for (int y = yb; y >= ya; y--) {
                boolean found = false;
                for (int x = fx0; x <= fx1; x++) {
                    if (creamAt(x, y)) { found = true; break; }
                }
                if (found) { fy1 = y; break; }
            }
            b.x0 = fx0; b.x1 = fx1; b.y0 = fy0; b.y1 = fy1;
            float areaC = cArea[k];
            b.cx = (cSx[k] / areaC) * step + step * 0.5f;
            b.cy = (cSy[k] / areaC) * step + step * 0.5f;
            int w = fx1 - fx0 + 1;
            int h = fy1 - fy0 + 1;
            b.maskArea = cArea[k];
            b.area = cArea[k] * step * step;
            b.fill = (float) (cArea[k] * (double) step * step) / (float) ((double) w * h);
            b.clipped = (fx0 <= 0) || (fx1 >= width - 1);
        }
        // сортировка по y0 (сверху вниз), затем по x0
        for (int i = 0; i < count - 1; i++) {
            for (int j = i + 1; j < count; j++) {
                if (out[j].y0 < out[i].y0 || (out[j].y0 == out[i].y0 && out[j].x0 < out[i].x0)) {
                    Block t = new Block();
                    t.copyFrom(out[i]);
                    out[i].copyFrom(out[j]);
                    out[j].copyFrom(t);
                }
            }
        }
    }

    private boolean creamAt(int x, int y) {
        if (y >= validRows || y < 0 || x < 0 || x >= width) return false;
        if (srcInt4) {
            int v = src.getInt(y * srcRowStride + (x << 2));
            return isCream(v & 0xFF, (v >>> 8) & 0xFF, (v >>> 16) & 0xFF);
        }
        int p = y * srcRowStride + x * srcPixelStride;
        return isCream(src.get(p) & 0xFF, src.get(p + 1) & 0xFF, src.get(p + 2) & 0xFF);
    }
}
