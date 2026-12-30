package com.towerbot;

/**
 * Логика автоплеера (v4, простая и точная).
 *   1. Цель targetX — центр верхнего блока башни. После каждого приземления он считается как
 *      (старый центр + точка остановки упавшего блока)/2 — маска башни «плывёт», а так нет.
 *   2. Летящий блок: центр масс (субпиксель), регрессия по текущей ветви (до 96 замеров).
 *   3. Обучение на КАЖДОЙ платформе заново (после тапа сброс): тап, когда скорости двух проходов
 *      подряд совпали (agreeFrac), иначе после maxBranches проходов.
 *   4. Тап: момент пересечения по прямой регрессии, T = t + deltaMs (задержка ввода,
 *      подбирается сама по приземлениям); жест уходит с задержкой T-now (dispatchGesture).
 * Чистая Java, без Android: тестируется на ПК.
 */
public final class BotEngine {

    /** Решение на кадр: нужно ли тапнуть и когда. */
    public static final class Action {
        public boolean tap = false;
        public long tapStartUptime = 0;   // uptimeMillis, когда должен начаться жест
        public int tapX = 0, tapY = 0;    // координаты в пикселях кадра

        public void clear() {
            tap = false;
            tapStartUptime = 0;
            tapX = 0;
            tapY = 0;
        }
    }

    // ---------- состояния ----------
    public static final int S_WAIT_TOWER = 0;   // ищем башню / ждём, пока она «устоится»
    public static final int S_WAIT_BLOCK = 1;   // цель есть, ждём летящий блок
    public static final int S_TRACK = 2;        // ведём летящий блок
    public static final int S_TAP_SENT = 3;     // тап запланирован, ждём приземления

    // ---------- настройки ----------
    public float deltaMs = 0f;          // поправка к моменту тапа (≈ −задержка ввода), мс
    public float biasR = 0f, biasL = 0f; // добавка к deltaMs для хода вправо / влево (мс): у направлений задержка своя
    public float gain = 0.8f;           // коэффициент автокалибровки
    public float leadMaxMs = 110f;      // за сколько мс до тапа максимум планируем жест
    public float leadMinMs = 6f;        // минимальный запас до старта жеста
    public float minSpeedPxS = 30f;     // ниже этой скорости блок считается стоящим
    public float ampFrac = 0.29f;       // начальная оценка половины хода блока (доля ширины экрана)
    public float tapXFrac = 0.5f;       // куда тапать (доли экрана)
    public float tapYFrac = 0.30f;
    public boolean enableIdle = false;  // автонажатие «ИГРАТЬ» (по умолчанию выключено)
    public float idleMs = 2500f;

    // ---------- наблюдение по проходам ----------
    public float agreeFrac = 0.08f;     // допустимое расхождение скорости соседних проходов («обучился»)
    public float prefDir = 1f;          // тап только на ходу вправо (+1) / влево (-1)
    public int maxBranches = 8;         // максимум проходов ожидания, после — тап по лучшей оценке

    // ---------- наблюдаемое состояние (для панели) ----------
    public int state = S_WAIT_TOWER;
    public float targetX = -1f;         // центр верхнего блока башни (px кадра)
    public int towerW = 0;              // ширина верхнего блока башни
    public int tapCount = 0;            // сколько тапов запланировано
    public int placeCount = 0;          // сколько блоков приземлилось
    public int lastOffsetPx = 0;        // ошибка последнего приземления (смещение блока, px)
    public float lastTimingErrMs = 0f;  // то же в миллисекундах
    public float ampL = 0f, ampR = 0f;  // оценки половины хода влево/вправо от цели, px
    public int lastCrossings = 0;       // сколько пересечений было пропущено (наблюдений) перед последним тапом
    public int passCount = 0;           // сколько пересечений цели уже наблюдено для текущего блока
    public float lastPredictDiffMs = 0f;// последнее расхождение прогнозов (ветвь vs интервал), мс
    public String status = "";

    private int towerX0 = -1, towerX1 = -1;
    private float towerSumCx = 0f;
    private int towerN = 0;
    private int stableFrames = 0;
    private long towerChangedMs = 0;
    private boolean towerConsumed = false;
    private long lastTowerSeenMs = 0;

    private boolean pending = false;
    private float pendingTargetX = -1f;
    private float pendingV = 0f;
    private long pendingTapUptime = 0;
    private long lastTapMs = 0;
    private long lastActiveMs = 0;
    private long lastIdleTapMs = 0;

    // точка остановки упавшего блока (видна по кадрам после тапа)
    private boolean stopOk = false;
    private boolean stopPrevValid = false;
    private float stopPrevX = 0f;
    private float stopX = 0f;
    private int stopRun = 0;

    private static final int STABLE_FRAMES = 5;
    private static final long STABLE_MS = 90;

    // выборка для оценки скорости (текущая ветвь движения — после последнего разворота)
    private static final int VN_MAX = 96;
    private static final int MIN_PLAN_SAMPLES = 16;   // длинная база регрессии для точной скорости
    private final long[] vt = new long[VN_MAX];
    private final float[] vx = new float[VN_MAX];
    private int vn = 0;

    private float learnedSpeed = 0f;   // измеренная скорость блока (px/с, модуль)
    private int branchesDone = 0;      // сколько ветвей (проходов) текущего блока завершено
    private float prevSpeed = 0f;      // скорость предыдущего прохода ЭТОЙ платформы
    private int agreeCount = 0;        // сколько раз подряд скорости проходов совпали (= «обучился»)

    private boolean firstFrame = true;
    private int lastW = 720;
    private boolean clippedGap = false;
    private int branchDir = 0;

    public BotEngine() {
        lastActiveMs = 0;
    }

    /** Полный сброс (новая сессия). */
    public void reset(long nowMs) {
        state = S_WAIT_TOWER;
        targetX = -1f;
        towerW = 0;
        towerX0 = -1;
        towerX1 = -1;
        towerN = 0;
        stableFrames = 0;
        towerConsumed = false;
        pending = false;
        vn = 0; branchDir = 0;
        resetPasses();
        stopOk = false; stopPrevValid = false; stopRun = 0;
        lastActiveMs = nowMs;
        lastIdleTapMs = 0;
        lastTowerSeenMs = nowMs;
        tapCount = 0;
        placeCount = 0;
        lastOffsetPx = 0;
        lastTimingErrMs = 0f;
        ampL = 0f; ampR = 0f;
        lastCrossings = 0;
    }

    private void resetPasses() {
        branchesDone = 0;
        passCount = 0;
        lastPredictDiffMs = 0f;
        learnedSpeed = 0f; prevSpeed = 0f; agreeCount = 0;   // новая платформа — учимся заново
    }

    // ------------------------------------------------------------------

    /** Похож ли прямоугольник на верхнюю грань блока (параллелограмм). */
    public static boolean isBlockShape(Detector.Block b, int W) {
        int w = b.width();
        int h = b.height();
        if (w < 0.045f * W) return false;
        if (h < 0.25f * w) return false;
        if (h > 0.85f * w) return false;
        if (b.fill < 0.22f || b.fill > 0.72f) return false;
        return true;
    }

    /**
     * Обработать очередной кадр.
     *
     * @param frameTimeNs метка времени кадра (System.nanoTime()-база), 0 если неизвестна
     * @param nowMs       текущее SystemClock.uptimeMillis() (или аналог в тесте)
     * @param comps       компоненты от детектора (отсортированы по y0 сверху вниз)
     * @param n           количество компонент
     * @param W, H        размеры кадра
     * @param out         сюда записывается решение
     */
    public void onFrame(long frameTimeNs, long nowMs, Detector.Block[] comps, int n, int W, int H, Action out) {
        out.clear();
        if (firstFrame) {
            firstFrame = false;
            lastActiveMs = nowMs;
            lastTowerSeenMs = nowMs;
            lastIdleTapMs = nowMs;
        }
        if (ampL <= 0f) ampL = ampFrac * W;
        if (ampR <= 0f) ampR = ampFrac * W;
        lastW = W;

        long tFrame = nowMs;
        if (frameTimeNs != 0) {
            long ageMs = (System.nanoTime() - frameTimeNs) / 1_000_000L;
            if (ageMs >= 0 && ageMs <= 300) tFrame = nowMs - ageMs;
        }

        // --- 1. Классификация (проверена на записях игры: 16:40, 19:30, 00:51) ---
        // Две «фигуры» (верхняя грань блока): верхняя — летящий блок, вторая по высоте (рядом
        // с ней по y) — верхний блок башни. Одна фигура: после тапа/в ожидании башни или
        // совпала с сохранённым bbox башни — это башня, иначе это летящий блок.
        Detector.Block first = null, second = null;
        for (int i = 0; i < n; i++) {
            Detector.Block b = comps[i];
            if (!isBlockShape(b, W)) continue;
            if (first == null) first = b;
            else if (second == null && b.y0 <= first.y1 + 0.12f * H) second = b;
        }
        Detector.Block hover = null, tower = null;
        if (second != null) {
            hover = first;
            tower = second;
        } else if (first != null) {
            boolean looksLikeTower = towerX0 >= 0
                    && Math.abs(first.x0 - towerX0) <= 4 && Math.abs(first.x1 - towerX1) <= 4;
            if (state == S_TAP_SENT || state == S_WAIT_TOWER || looksLikeTower) {
                tower = first;
            } else {
                hover = first;
            }
        }

        // --- 2. Башня: ждём, пока верхний блок «устоится», и усредняем его центр ---
        // Служит только для первичного захвата башни (когда цель ещё неизвестна): после
        // каждого тапа центр считается по точке остановки упавшего блока (см. onTowerSettled),
        // потому что маску башни портит летящий блок, проходящий поверх неё.
        boolean towerChangedNow = false;
        if (tower != null) {
            lastTowerSeenMs = nowMs;
            boolean changed = tower.x0 != towerX0 || tower.x1 != towerX1;
            if (changed) {
                towerX0 = tower.x0;
                towerX1 = tower.x1;
                towerChangedMs = nowMs;
                stableFrames = 0;
                towerConsumed = false;
                towerSumCx = tower.cx;
                towerN = 1;
                towerChangedNow = true;
            } else {
                stableFrames++;
                float mean = towerSumCx / towerN;
                if (Math.abs(tower.cx - mean) > 1.2f) {
                    towerSumCx = tower.cx;      // форма/центр «поехал» — копим заново
                    towerN = 1;
                } else {
                    towerSumCx += tower.cx;
                    towerN++;
                }
            }
            if (!towerConsumed && stableFrames >= STABLE_FRAMES && towerN >= 3
                    && nowMs - towerChangedMs >= STABLE_MS) {
                towerConsumed = true;
                onTowerSettled(towerSumCx / towerN, tower.x1 - tower.x0 + 1, nowMs);
            }
        }

        // --- 2b. Точка остановки упавшего блока ---
        // После тапа блок ещё немного летит, затем останавливается и падает. Его центр X
        // в момент остановки — это позиция блока, которую учла игра (её же видно по тому,
        // где оказался новый верхний блок). Ловим: 4 кадра подряд центр не меняется.
        if (pending && !stopOk && hover != null && !hover.clipped
                && nowMs - pendingTapUptime >= 25) {
            float hx = hover.cx;
            if (stopPrevValid && Math.abs(hx - stopPrevX) <= 0.7f) stopRun++;
            else stopRun = 1;
            stopPrevX = hx;
            stopPrevValid = true;
            if (stopRun >= 4 && Math.abs(hx - pendingTargetX) < 0.8f * W) {
                stopX = hx;
                stopOk = true;
            }
        }

        // --- 3. Что происходит после отправленного тапа ---
        if (state == S_TAP_SENT) {
            if (towerChangedNow) {
                state = S_WAIT_TOWER;
                vn = 0; branchDir = 0;
            } else if (pending && nowMs - pendingTapUptime > 1500) {
                // тап не сработал — возвращаемся к слежению за блоком
                pending = false;
                state = S_TRACK;
                vn = 0; branchDir = 0;
                resetPasses();
            }
        }

        // --- 4. Если башня пропала (игра окончена) — сбрасываем цель ---
        if (state != S_WAIT_TOWER && nowMs - lastTowerSeenMs > 3000) {
            state = S_WAIT_TOWER;
            targetX = -1f;
            towerW = 0;
            towerX0 = -1;
            towerX1 = -1;
            towerConsumed = false;
            pending = false;
            vn = 0; branchDir = 0;
            resetPasses();
        }

        // --- 5. Ожидание летящего блока ---
        if (state == S_WAIT_BLOCK && hover != null && targetX > 0) {
            state = S_TRACK;
            vn = 0; branchDir = 0;
            resetPasses();
        }

        // --- 6. Слежение за летящим блоком и планирование тапа ---
        if (state == S_TRACK) {
            if (hover != null && targetX > 0 && !hover.clipped) {
                float cx = hover.cx;
                if (clippedGap) {
                    // пока блок был обрезан краем экрана, мог быть разворот — ветвь заново,
                    // и амплитуду по такому «краю» не уточняем
                    clippedGap = false;
                    learnBranch();              // дошли до края экрана — проход завершён
                    vn = 0; branchDir = 0;
                }
                if (vn >= 1) {
                    long lastT = vt[vn - 1];
                    float lastX = vx[vn - 1];
                    if (tFrame <= lastT) {
                        // тот же момент времени — заменяем последний замер
                        vx[vn - 1] = cx;
                    } else if (Math.abs(cx - lastX) > 0.10f * W) {
                        vn = 0; branchDir = 0; resetPasses();                 // скачок: блок подменился
                    }
                }
                // Разворот на краю: смещение за два интервала направлено против ветви
                // (устойчивее, чем сравнение соседних шагов: на развороте бывает
                // «плато» из одинаковых замеров, когда блок упёрся в край).
                if (vn >= 2 && branchDir != 0) {
                    float d2 = cx - vx[vn - 2];
                    long t2 = tFrame - vt[vn - 2];
                    if (t2 > 0 && Math.abs(d2) > 1.2f && d2 * branchDir < 0f) {
                        learnBranch();
                        updateAmp(branchDir, vx[vn - 2]);
                        vt[0] = vt[vn - 2];
                        vx[0] = vx[vn - 2];
                        vn = 1;
                        branchDir = 0;
                    }
                }
                addSample(tFrame, cx);
                if (branchDir == 0 && vn >= 2) {
                    float d = vx[vn - 1] - vx[vn - 2];
                    if (Math.abs(d) > 0.5f) branchDir = d > 0 ? 1 : -1;
                }
                // «Активность» — только если блок реально сместился за 200 мс
                if (vn >= 2) {
                    if (Math.abs(cx - vx[0]) > 0.025f * W && tFrame - vt[0] >= 160) lastActiveMs = nowMs;
                }
                if (vn >= 4) {
                    float v = velocity();
                    if (Math.abs(v) >= minSpeedPxS) {
                        if (tryPlan(tFrame, nowMs, cx, v, W, H, out)) return;
                    }
                }
            } else if (hover != null) {
                clippedGap = true;          // блок у края экрана — замер пропущен
            }
        }

        // --- 7. Простой (по умолчанию выключено — «ИГРАТЬ» нажимает пользователь) ---
        if (enableIdle && state != S_TAP_SENT && nowMs - lastActiveMs > idleMs && nowMs - lastIdleTapMs > idleMs) {
            out.tap = true;
            out.tapStartUptime = nowMs + 5;
            out.tapX = Math.round(W * tapXFrac);
            out.tapY = Math.round(H * tapYFrac);
            lastIdleTapMs = nowMs;
            lastActiveMs = nowMs;
        }
    }

    /** Тап не удалось отправить — отменяем ожидание приземления. */
    public void cancelPending() {
        pending = false;
        stopOk = false; stopPrevValid = false; stopRun = 0;
        if (state == S_TAP_SENT) {
            state = S_TRACK;
            vn = 0; branchDir = 0;
            resetPasses();
        }
    }

    /** Закончилась ветвь (разворот): запоминаем её скорость — «наблюдение» за проходом. */
    private void learnBranch() {
        if (vn < 40) return;   // короткие обрывки ветви (у края) — не учимся
        float sp = Math.abs(velocity());
        if (sp < minSpeedPxS) return;
        // «обучился» = скорости двух проходов подряд совпали (блок идёт ровно, замеры чистые)
        if (prevSpeed > 0f && Math.abs(sp - prevSpeed) <= agreeFrac * prevSpeed) agreeCount++;
        else agreeCount = 0;
        learnedSpeed = (agreeCount > 0) ? 0.5f * (learnedSpeed + sp) : sp;
        prevSpeed = sp;
        branchesDone++;
        passCount = branchesDone;
    }

    /**
     * Планирование тапа по текущей ветви. Условия точности:
     *  - блок сделал >=1 полный проход и «обучился» (скорости проходов совпали);
     *  - в ветви >= 8 замеров (длинная база регрессии), скорость ветви совпадает с измеренной
     *    на прошлых проходах (иначе замеры шумные — ждём следующую ветвь);
     *  - цель впереди, момент пересечения берётся по прямой регрессии (центр масс выборки),
     *    а не по последнему кадру.
     */
    private boolean tryPlan(long tFrame, long nowMs, float cx, float v, int W, int H, Action out) {
        float d = v > 0 ? 1f : -1f;
        float sp = Math.abs(v);
        if (sp < minSpeedPxS || targetX <= 0f || vn < MIN_PLAN_SAMPLES) return false;
        if (branchesDone < 1) return false;                    // хотя бы один полный проход
        // Тап — когда бот обучился на этой платформе (скорости проходов совпали и текущая ветвь
        // с ними согласна); если не обучился за maxBranches проходов — тап по лучшей оценке.
        boolean learned = agreeCount >= 1 && Math.abs(sp - learnedSpeed) <= agreeFrac * learnedSpeed;
        if (!learned && branchesDone < maxBranches) return false;
        // Тапаем всегда на ходу в одну сторону: у направлений своя задержка, и тогда поправка
        // сходится к одной величине (иначе ошибка чередуется ±). Если не дождались — любая сторона.
        if (d != prefDir && branchesDone < maxBranches) return false;
        if ((targetX - cx) * d <= 0f) return false;            // цель позади — ждём разворота

        long t0 = vt[0];
        double st = 0, sx = 0;
        for (int i = 0; i < vn; i++) { st += vt[i] - t0; sx += vx[i]; }
        double tb = t0 + st / vn, xb = sx / vn;
        float spUse = learnedSpeed > 0f ? 0.5f * (sp + learnedSpeed) : sp;
        float tPred = (float) (tb + (targetX - xb) / (d * spUse) * 1000.0);
        lastPredictDiffMs = 0f;

        float t1 = tPred - tFrame;
        float dEff = deltaMs + (d > 0 ? biasR : biasL);
        float base = (float) (nowMs - tFrame) - dEff;
        if (t1 < base + leadMinMs || t1 > base + leadMaxMs) return false;
        long T = Math.round(tPred + dEff);
        if (T < nowMs + 2) return false;

        out.tap = true;
        out.tapStartUptime = T;
        out.tapX = Math.round(W * tapXFrac);
        out.tapY = Math.round(H * tapYFrac);
        pending = true;
        pendingTargetX = targetX;
        pendingV = d * spUse;
        pendingTapUptime = T;
        lastTapMs = nowMs;
        lastCrossings = branchesDone;
        tapCount++;
        stopOk = false; stopPrevValid = false; stopRun = 0;
        vn = 0; branchDir = 0;
        state = S_TAP_SENT;
        resetPasses();          // после тапа всё обнуляем: следующая платформа — учимся заново
        return true;
    }

    private void updateAmp(float dir, float xExtreme) {
        int W = lastW;
        float a = Math.abs(xExtreme - targetX);
        if (a < 0.10f * W || a > 0.55f * W) return;
        if (dir > 0) ampR = ampR * 0.75f + a * 0.25f;
        else ampL = ampL * 0.75f + a * 0.25f;
    }

    private void onTowerSettled(float newCenter, int newWidth, long nowMs) {
        if (pending) {
            boolean usedStop = stopOk;
            // Блок приземлился со смещением offset от центра башни. После среза новый центр
            // башни сдвигается на offset/2, значит offset = 2*(newCenter - старая цель).
            // Если видна точка остановки упавшего блока — она и есть позиция блока в момент,
            // когда игра учла тап: offset = x_stop - старая цель.
            float offset;
            if (usedStop) {
                offset = stopX - pendingTargetX;
            } else {
                // точка остановки не поймана: величина среза = уменьшение ширины, знак — по маске
                float dw = Math.max(0f, towerW - newWidth);
                float sgn = (newCenter >= pendingTargetX) ? 1f : -1f;
                offset = (dw > 3f) ? sgn * dw : 0f;
            }
            lastOffsetPx = Math.round(offset);
            long sinceTapMs = nowMs - pendingTapUptime;
            if (Math.abs(offset) >= 1.0f && Math.abs(pendingV) >= minSpeedPxS
                    && Math.abs(offset) <= 0.45f * Math.max(newWidth, 40)
                    && sinceTapMs >= 80 && sinceTapMs <= 1500) {
                float errMs = offset / pendingV * 1000f;   // на сколько мс мы промахнулись по времени
                if (Math.abs(errMs) <= 450f) {
                    lastTimingErrMs = errMs;
                    // Большая ошибка — сходимся быстро, малая — медленно усредняем,
                    // чтобы шум отдельных приземлений не дёргал поправку.
                    float g = gain * (Math.abs(errMs) > 45f ? 0.94f : 0.45f);   // gain=0 — калибровка выключена
                    // Общая поправка — полный шаг (как раньше, сходится вдвое за блок);
                    // добавка своего направления — малая доля шага (у направлений задержка своя).
                    float step = -g * errMs;
                    deltaMs += step;
                    if (pendingV > 0) biasR += 0.3f * step; else biasL += 0.3f * step;   // запас: при смене направления
                    if (biasR > 60f) biasR = 60f; if (biasR < -60f) biasR = -60f;
                    if (biasL > 60f) biasL = 60f; if (biasL < -60f) biasL = -60f;
                    if (deltaMs > 80f) deltaMs = 80f;      // больше +80 мс окно тапа становится пустым
                    if (deltaMs < -450f) deltaMs = -450f;
                }
            }
            // Новый центр башни: пересечение старого блока и блока-призрака → (старый + x_stop)/2.
            // Ошибка оценки центра при этом уменьшается вдвое на каждом блоке.
            targetX = pendingTargetX + 0.5f * offset;
            pending = false;
            placeCount++;
        } else {
            // Замер по маске (без тапа): первичный захват башни, смена башни (обучение → игра,
            // новая игра) или башня, поставленная не нашим тапом. Пока блок летит (S_TRACK),
            // так не обновляем: летящий блок перекрывает грань и смещает её центр масс.
            // Дальше цель ведётся только по точкам остановки; маска её не трогает.
            boolean newTower = towerW == 0 || newWidth > 1.6f * towerW || newWidth < 0.5f * towerW;
            if (targetX < 0f || newTower) targetX = newCenter;
        }
        towerW = newWidth;
        if (state == S_TAP_SENT || state == S_WAIT_TOWER) {
            state = S_WAIT_BLOCK;
            vn = 0; branchDir = 0;
        }
    }

    private void addSample(long tMs, float x) {
        if (vn > 0 && tMs <= vt[vn - 1]) {
            vt[vn - 1] = tMs;
            vx[vn - 1] = x;
            return;
        }
        if (vn == VN_MAX) {
            System.arraycopy(vt, 1, vt, 0, VN_MAX - 1);
            System.arraycopy(vx, 1, vx, 0, VN_MAX - 1);
            vn = VN_MAX - 1;
        }
        vt[vn] = tMs;
        vx[vn] = x;
        vn++;
    }

    /** Скорость блока, px/с (знак = направление), линейная регрессия по выборке. */
    private float velocity() {
        int m = vn;
        if (m < 2) return 0f;
        long t0 = vt[0];
        double st = 0, sx = 0, stt = 0, stx = 0;
        for (int i = 0; i < m; i++) {
            double t = vt[i] - t0;
            double x = vx[i];
            st += t;
            sx += x;
            stt += t * t;
            stx += t * x;
        }
        double den = m * stt - st * st;
        if (den <= 1e-9) return 0f;
        double vPerMs = (m * stx - st * sx) / den;
        return (float) (vPerMs * 1000.0);
    }
}
