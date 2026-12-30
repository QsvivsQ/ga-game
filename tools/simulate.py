#!/usr/bin/env python3
"""
Симуляция игры «Башня» + логики бота (зеркало BotEngine.java) для проверки,
что автокалибровка сходится и башня дорастает до 999 блоков.

Параметры игры взяты из разбора видео (720x1600):
  * начальная ширина блока 374 px, допуск «идеального» попадания ~5.75 px;
  * при промахе |offset| > TOL блок срезается: w -= |offset|, центр сдвигается на offset/2;
  * скорость блока растёт с числом блоков: v(k) ≈ 158 + 3.5*k px/s (до потолка vmax);
  * блок летает между tx-A и tx+A (A ≈ 210 px), разворачивается на краях;
  * игра обновляется 60 раз в секунду (позиция блока квантуется шагом v/60 px).
"""
import sys
import numpy as np

DT = 1000.0 / 60.0
TOL = 5.75
W0 = 374.0
AMP = 210.0
SPAWN_DELAY = 250.0     # мс от тапа до появления следующего блока
LEAD_MAX = 80.0


def run(seed=1, n_blocks=999, vmax=None, quantized=True, jitter_ms=0.0,
        delta0=0.0, gain=0.7, cap_delay=DT, verbose=False, center_first=False, calibrated=False):
    rng = np.random.default_rng(seed)
    tx = 360.0                 # центр башни (дробный)
    w = W0                     # ширина верхнего блока
    k = 0                      # поставлено блоков
    t = 0.0                    # мс
    # состояние блока
    direction = +1             # +1: летит слева направо
    bx = tx - AMP              # позиция блока (центр)
    spawn_t = 0.0
    moving = False
    # бот
    delta = delta0
    samples = []               # (t_frame, cx_measured)
    tap_T = None               # запланированный тап (мс)
    tap_v = 0.0
    tap_target = tx
    pending = False
    waiting_land = False
    land_t = 0.0
    # статистика
    cuts = 0
    perfect = 0
    offsets = []
    widths = []
    taps = 0
    misses = 0
    frame_no = 0
    # очередь «эффектов» тапа
    tap_events = []            # (t_register, bx_at_register)

    # виртуальная история позиций блока по кадрам игры (для задержки захвата)
    hist = []                  # (t, bx, tx, w, moving, dir)

    while k < n_blocks and t < 3600_000:
        frame_no += 1
        t = frame_no * DT

        # ---- 1. игра обновляет блок ----
        if not moving and t >= spawn_t:
            moving = True
            direction = -direction
            # небольшой случайный разброс фазы спавна (как в реальной игре)
            bx = tx + direction * (AMP + rng.uniform(-25, 25))
            samples = []
        if moving:
            v_now = 158.0 + 3.5 * k
            if vmax is not None:
                v_now = min(v_now, vmax)
            bx += direction * v_now * DT / 1000.0
            if direction > 0 and bx >= tx + AMP:
                bx = tx + AMP
                direction = -1
                samples = []
            elif direction < 0 and bx <= tx - AMP:
                bx = tx - AMP
                direction = +1
                samples = []
        hist.append((t, bx, tx, w, moving, direction))

        # ---- 2. обработка зарегистрированного тапа (события) ----
        if tap_events and tap_events[0][0] <= t + 1e-9:
            _, bx_reg = tap_events.pop(0)
            offset = bx_reg - tx
            offsets.append(offset)
            if abs(offset) <= TOL:
                perfect += 1
            else:
                cuts += 1
                if abs(offset) > w / 2.0:
                    misses += 1
                    break
                tx += offset / 2.0
                w -= abs(offset)
            k += 1
            widths.append(w)
            # бот увидит новый центр башни (округление до 0.5 px)
            new_tx_meas = round(tx * 2) / 2.0
            off_meas = 2.0 * (new_tx_meas - tap_target)
            if abs(off_meas) >= 2.0 and abs(tap_v) > 30:
                delta -= gain * (off_meas / tap_v * 1000.0)
                if center_first and not calibrated:
                    delta -= DT / 2.0          # первый промах: сразу целимся в середину межкадрового окна
                calibrated = True
                delta = max(-200.0, min(200.0, delta))
            moving = False
            pending = False
            land_t = t
            spawn_t = t + SPAWN_DELAY + rng.uniform(-40, 40)
            samples = []
            if verbose and (k <= 12 or k % 100 == 0):
                print("k=%4d t=%8.0f offset=%+6.2f w=%6.1f tx=%7.1f v=%5.0f delta=%+6.1f"
                      % (k, t, offset, w, tx, v_now, delta))
            continue

        # ---- 3. бот получает кадр (с задержкой cap_delay) ----
        if pending:
            continue
        idx = len(hist) - 1 - int(round(cap_delay / DT))
        if idx < 0 or not hist[idx][4]:
            continue
        _, bx_s, tx_s, w_s, _, dir_s = hist[idx]
        t_frame = hist[idx][0]
        cx = round(bx_s * 2) / 2.0          # измерение: bbox центр, шаг 0.5 px
        if len(samples) > 0 and samples[-1][0] >= t_frame:
            continue
        samples.append((t_frame, cx))
        if len(samples) > 12:
            samples.pop(0)
        # разворот на краю -> сброс выборки (как в BotEngine)
        if len(samples) >= 3:
            d1 = samples[-2][1] - samples[-3][1]
            d2 = samples[-1][1] - samples[-2][1]
            if d1 * d2 < 0:
                samples = samples[-1:]
        if len(samples) < 3:
            continue
        ts = np.array([s[0] for s in samples])
        xs = np.array([s[1] for s in samples])
        v = np.polyfit(ts, xs, 1)[0] * 1000.0   # px/s
        if abs(v) < 25:
            continue
        t_rem = (tx_s - cx) / v * 1000.0
        if t_rem > -2 and t_rem < 400:
            T = t_frame + t_rem + delta
            now = t
            if now + 2 <= T <= now + LEAD_MAX:
                taps += 1
                pending = True
                tap_v = v
                tap_target = tx_s
                jit = rng.uniform(-jitter_ms, jitter_ms) if jitter_ms > 0 else 0.0
                t_reg_event = T + jit
                if quantized:
                    # игра применит тап на ближайшем своём кадре
                    n_reg = int(np.ceil((t_reg_event - 1e-9) / DT))
                    t_reg = n_reg * DT
                    bx_reg = bx + direction * (min(158.0 + 3.5 * k, vmax or 1e9) * (t_reg - t) / 1000.0)
                else:
                    t_reg = t_reg_event
                    bx_reg = bx + direction * (min(158.0 + 3.5 * k, vmax or 1e9) * (t_reg - t) / 1000.0)
                tap_events.append((t_reg, bx_reg))
                samples = []
    return dict(k=k, w=w, tx=tx, cuts=cuts, perfect=perfect, taps=taps, misses=misses,
                offsets=offsets, widths=widths, delta=delta)


def summary(name, r):
    offs = np.array(r["offsets"]) if r["offsets"] else np.array([0.0])
    print("%-58s k=%4d w=%6.1f cuts=%3d perfect=%4d max|off|=%5.2f mean|off|=%4.2f delta=%+5.1f"
          % (name, r["k"], r["w"], r["cuts"], r["perfect"], np.max(np.abs(offs)), np.mean(np.abs(offs)), r["delta"]))


if __name__ == "__main__":
    print("=== Симуляция «Башня» + бот (зеркало BotEngine), цель 999 блоков ===")
    for vmax, label in [(None, "скорость растёт линейно без потолка"),
                        (350.0, "потолок скорости 350 px/s"),
                        (400.0, "потолок скорости 400 px/s"),
                        (500.0, "потолок скорости 500 px/s")]:
        for seed in (1, 2, 3):
            r = run(seed=seed, vmax=vmax, quantized=True, jitter_ms=2.0, delta0=0.0)
            summary("%s; seed=%d" % (label, seed), r)
    print()
    print("--- Непрерывный ввод (игра не квантует тап по кадрам) ---")
    for vmax, label in [(None, "без потолка"), (500.0, "потолок 500")]:
        r = run(seed=1, vmax=vmax, quantized=False, jitter_ms=2.0)
        summary(label + " (непрерывный ввод)", r)
    print()
    print("--- Проверка автокалибровки при разной начальной задержке ---")
    for d0 in (0.0, 20.0, 40.0, -20.0):
        r = run(seed=1, vmax=400.0, quantized=True, jitter_ms=2.0, delta0=d0)
        summary("delta0=%+.0f мс" % d0, r)
    print()
    r = run(seed=1, vmax=400.0, quantized=True, jitter_ms=2.0, verbose=True)
