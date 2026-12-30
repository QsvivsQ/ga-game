package com.towerbot;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Экран настройки: три разрешения и кнопка запуска.
 */
public class MainActivity extends Activity {

    private static final int REQ_PROJECTION = 101;

    private TextView tvOverlay, tvAcc, tvState;
    private Button btnOverlay, btnAcc, btnStart, btnStop;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 5);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    private View buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(0xFF0E1626);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);
        sv.addView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("Автоплеер «Башня»");
        title.setTextColor(Color.WHITE);
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Играет в «Башню» на Яндекс Играх сам: смотрит на экран, ловит момент, когда блок "
                + "поравнялся с башней, и тапает. «ИГРАТЬ» нажимаете сами. Настройка занимает минуту.");
        sub.setTextColor(0xFFB8C4D8);
        sub.setTextSize(14);
        sub.setPadding(0, dp(6), 0, dp(14));
        root.addView(sub);

        // --- шаг 1: оверлей ---
        tvOverlay = addStatusRow(root, "1. Показ поверх других окон");
        btnOverlay = addButton(root, "Разрешить показ поверх окон", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this, "Не удалось открыть настройки", Toast.LENGTH_SHORT).show();
                }
            }
        });

        // --- шаг 2: спец. возможности ---
        tvAcc = addStatusRow(root, "2. Служба специальных возможностей (для тапов)");
        btnAcc = addButton(root, "Открыть «Спец. возможности»", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    Toast.makeText(MainActivity.this,
                            "Найдите «Автоплеер Башня» и включите", Toast.LENGTH_LONG).show();
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this, "Не удалось открыть настройки", Toast.LENGTH_SHORT).show();
                }
            }
        });

        // --- шаг 3: запуск ---
        TextView tv3 = new TextView(this);
        tv3.setText("3. Запуск");
        tv3.setTextColor(Color.WHITE);
        tv3.setTextSize(16);
        tv3.setTypeface(Typeface.DEFAULT_BOLD);
        tv3.setPadding(0, dp(16), 0, dp(4));
        root.addView(tv3);

        TextView hint = new TextView(this);
        hint.setText("Сначала откройте игру: Яндекс Браузер → Яндекс Игры → «Башня» (или вкладка с игрой). "
                + "Потом вернитесь сюда и нажмите «ЗАПУСТИТЬ» — появится системное окно «Начать запись экрана?», "
                + "нажмите «Начать сейчас». Вернитесь в игру и нажмите «ИГРАТЬ» сами — автоплеер "
                + "подхватит игру, как только появится башня. Плавающая панель со статусом появится в левом верхнем углу.");
        hint.setTextColor(0xFFB8C4D8);
        hint.setTextSize(13);
        hint.setPadding(0, 0, 0, dp(10));
        root.addView(hint);

        btnStart = addButton(root, "ЗАПУСТИТЬ", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startAuto();
            }
        });
        btnStart.setBackground(makeBg(0xFF7CB342, 0xFF5E8F2E));

        btnStop = addButton(root, "ОСТАНОВИТЬ", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stopAuto();
            }
        });
        btnStop.setBackground(makeBg(0xFFC62828, 0xFF8E1B1B));

        Button btnTest = addButton(root, "ТЕСТ ТАПА (через 3 сек)", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                PlayerAccessibilityService acc = PlayerAccessibilityService.get();
                if (acc == null) {
                    Toast.makeText(MainActivity.this,
                            "Служба спец. возможностей НЕ подключена — включите её (шаг 2)",
                            Toast.LENGTH_LONG).show();
                    return;
                }
                android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
                long t = android.os.SystemClock.uptimeMillis() + 3000;
                boolean ok = acc.tap(dm.widthPixels / 2f, dm.heightPixels * 0.5f, t, 60);
                Toast.makeText(MainActivity.this,
                        ok ? "Через 3 сек — тап в центр экрана. Сверните приложение и смотрите (например, на главный экран)"
                                : "Тап не отправлен: dispatchGesture вернул false",
                        Toast.LENGTH_LONG).show();
            }
        });
        btnTest.setBackground(makeBg(0xFF2B4C7E, 0xFF1E365B));

        tvState = new TextView(this);
        tvState.setTextColor(0xFFB8C4D8);
        tvState.setTextSize(13);
        tvState.setPadding(0, dp(10), 0, 0);
        root.addView(tvState);

        Button btnReset = addButton(root, "Сбросить калибровку задержки", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Prefs.setDeltaMs(MainActivity.this, 0f);
                Toast.makeText(MainActivity.this, "Калибровка сброшена (0 мс). "
                        + "Бот подберёт задержку заново за 1–2 блока.", Toast.LENGTH_LONG).show();
                refresh();
            }
        });

        TextView about = new TextView(this);
        about.setText("\nКак это работает: приложение захватывает экран, находит на кадре кремовую "
                + "верхнюю грань летящего блока и верхнего блока башни, считает скорость блока и "
                + "планирует тап точно на момент совпадения центров. Задержку ввода (она у всех "
                + "телефонов разная) бот подбирает сам по результатам приземлений — на панели это "
                + "число «п», оно должно устояться после первых 2–4 блоков. «ИГРАТЬ» и старт игры "
                + "нажимаются вручную.\n\nПодсказки:\n• Во время игры не трогайте экран — лишние касания мешают.\n"
                + "• Если первые 2–3 блока срезались — это калибровка, дальше идёт ровно.\n"
                + "• Работает в Яндекс Браузере и Chrome. Нужна включённая запись экрана.\n"
                + "• Если после проигрыша нажать «ИГРАТЬ» — бот сам подхватит новую игру.");
        about.setTextColor(0xFF8FA0B8);
        about.setTextSize(12);
        about.setPadding(0, dp(16), 0, dp(16));
        root.addView(about);

        return sv;
    }

    private TextView addStatusRow(LinearLayout root, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(16);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(14), 0, dp(4));
        root.addView(t);
        return t;
    }

    private Button addButton(LinearLayout root, String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(15);
        b.setBackground(makeBg(0xFF2B4C7E, 0xFF1E365B));
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        lp.topMargin = dp(6);
        root.addView(b, lp);
        return b;
    }

    private GradientDrawable makeBg(int color, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(10));
        d.setStroke(dp(1), stroke);
        return d;
    }

    // ------------------------------------------------------------------

    private boolean canOverlay() {
        return Settings.canDrawOverlays(this);
    }

    private boolean accEnabled() {
        if (PlayerAccessibilityService.isReady()) return true;
        try {
            String enabled = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null) return false;
            String cn = getPackageName() + "/" + PlayerAccessibilityService.class.getName();
            String cn2 = getPackageName() + "/.PlayerAccessibilityService";
            return enabled.contains(cn) || enabled.contains(cn2);
        } catch (Throwable t) {
            return false;
        }
    }

    private void refresh() {
        boolean ov = canOverlay();
        boolean acc = accEnabled();
        tvOverlay.setText("1. Показ поверх других окон — " + (ov ? "✓ разрешено" : "✗ не разрешено"));
        tvOverlay.setTextColor(ov ? 0xFF7CB342 : 0xFFFF8A65);
        btnOverlay.setVisibility(ov ? View.GONE : View.VISIBLE);

        tvAcc.setText("2. Служба специальных возможностей — " + (acc ? "✓ включена" : "✗ выключена"));
        tvAcc.setTextColor(acc ? 0xFF7CB342 : 0xFFFF8A65);
        btnAcc.setVisibility(acc ? View.GONE : View.VISIBLE);

        boolean run = AutoPlayService.running;
        btnStart.setEnabled(!run);
        btnStart.setAlpha(run ? 0.5f : 1f);
        btnStop.setEnabled(run);
        btnStop.setAlpha(run ? 1f : 0.5f);
        String s = "Состояние: " + (run ? "АВТОПЛЕЕР РАБОТАЕТ" : "остановлен");
        if (acc && ov && !run) s += "\nВсё готово — жмите «ЗАПУСТИТЬ».";
        s += "\nСлужба спец. возможностей: "
                + (PlayerAccessibilityService.isReady() ? "подключена" : "НЕ подключена (переключите её в настройках)");
        s += String.format("\nСохранённая поправка: %+.1f мс", Prefs.deltaMs(this));
        tvState.setText(s);
    }

    private void startAuto() {
        if (!canOverlay()) {
            Toast.makeText(this, "Сначала разрешите показ поверх других окон (шаг 1)", Toast.LENGTH_LONG).show();
            return;
        }
        if (!accEnabled()) {
            Toast.makeText(this, "Сначала включите службу специальных возможностей (шаг 2)", Toast.LENGTH_LONG).show();
            return;
        }
        try {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            Intent intent = mpm.createScreenCaptureIntent();
            startActivityForResult(intent, REQ_PROJECTION);
        } catch (Throwable t) {
            Toast.makeText(this, "Не удалось запросить захват экрана: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void stopAuto() {
        try {
            Intent i = new Intent(this, AutoPlayService.class).setAction(AutoPlayService.ACTION_STOP);
            startService(i);
        } catch (Throwable ignored) {
        }
        refresh();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PROJECTION) return;
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, "Захват экрана отклонён", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Intent svc = new Intent(this, AutoPlayService.class);
            svc.setAction(AutoPlayService.ACTION_START);
            svc.putExtra(AutoPlayService.EXTRA_RESULT_CODE, resultCode);
            svc.putExtra(AutoPlayService.EXTRA_DATA, data);
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }
            Toast.makeText(this, "Автоплеер запущен. Откройте игру!", Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            Toast.makeText(this, "Ошибка запуска: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }
        refresh();
    }
}
