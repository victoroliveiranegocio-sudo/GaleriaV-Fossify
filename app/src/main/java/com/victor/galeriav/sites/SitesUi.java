package com.victor.galeriav.sites;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/**
 * Peças visuais compartilhadas das telas de Sites, só com o framework
 * Android (sem dependências novas): listas e ações em texto, diálogos
 * do sistema e cores lidas dos atributos do tema da Activity
 * (textColorPrimary/Secondary, colorAccent, colorBackground), para o
 * módulo acompanhar o tema claro/escuro do Fossify sem conhecer os
 * recursos dele. Equivale ao ui/sites/SitesUi do GaleriaV, trocando o
 * vidro fosco/tema próprio por Material simples.
 */
final class SitesUi {

    private SitesUi() {
    }

    /** Converte dp para pixels na densidade da tela. */
    static int dp(Context ctx, float value) {
        return Math.round(value
                * ctx.getResources().getDisplayMetrics().density);
    }

    // --- Cores do tema --------------------------------------------------------

    /** Cor de um atributo do tema; {@code fallback} se não resolvido. */
    static int themeColor(Context ctx, int attr, int fallback) {
        TypedValue v = new TypedValue();
        if (ctx.getTheme().resolveAttribute(attr, v, true)) {
            if (v.type >= TypedValue.TYPE_FIRST_COLOR_INT
                    && v.type <= TypedValue.TYPE_LAST_COLOR_INT) {
                return v.data;
            }
            if (v.resourceId != 0) {
                try {
                    return ctx.getColor(v.resourceId);
                } catch (Exception ignored) {
                    // Recurso não é cor: cai para o fallback.
                }
            }
        }
        return fallback;
    }

    static boolean isNight(Context ctx) {
        int mode = ctx.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK;
        return mode == Configuration.UI_MODE_NIGHT_YES;
    }

    static int textColor(Context ctx) {
        return themeColor(ctx, android.R.attr.textColorPrimary,
                isNight(ctx) ? Color.WHITE : Color.BLACK);
    }

    static int mutedColor(Context ctx) {
        return themeColor(ctx, android.R.attr.textColorSecondary,
                withAlpha(textColor(ctx), 0.65f));
    }

    static int accentColor(Context ctx) {
        int accent = themeColor(ctx, android.R.attr.colorAccent, 0);
        return accent != 0 ? accent : textColor(ctx);
    }

    static int backgroundColor(Context ctx) {
        return themeColor(ctx, android.R.attr.colorBackground,
                isNight(ctx) ? Color.BLACK : Color.WHITE);
    }

    /** Mesma cor com alfa proporcional (0..1). */
    static int withAlpha(int color, float alpha) {
        int a = Math.round(Color.alpha(color)
                * Math.max(0f, Math.min(1f, alpha)));
        return Color.argb(a, Color.red(color), Color.green(color),
                Color.blue(color));
    }

    // --- Vistas básicas -------------------------------------------------------

    static TextView text(Context ctx, String value, float sp, int color,
                         boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setText(value == null ? "" : value);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        if (bold) {
            tv.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return tv;
    }

    /** Fundo do toque (ripple do tema), sem borda nem placa. */
    static void touchBackground(View v) {
        TypedValue v2 = new TypedValue();
        if (v.getContext().getTheme().resolveAttribute(
                android.R.attr.selectableItemBackground, v2, true)
                && v2.resourceId != 0) {
            v.setBackgroundResource(v2.resourceId);
        }
    }

    /** Fundo sólido arredondado, sem borda (chip, marca de seleção). */
    static GradientDrawable rounded(int color, float radiusDp, Context ctx) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(color);
        d.setCornerRadius(dp(ctx, radiusDp));
        return d;
    }

    /** Recorta a vista em cantos arredondados (favicon, miniaturas). */
    static void clipRounded(final View v, final float radiusDp) {
        v.setClipToOutline(true);
        v.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(),
                        dp(view.getContext(), radiusDp));
            }
        });
    }

    /** Ação em texto tocável, como nas telas do GaleriaV. */
    static TextView action(Context ctx, String label, int color,
                           boolean bold, View.OnClickListener click) {
        TextView tv = text(ctx, label, 15, color, bold);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(ctx, 10), dp(ctx, 10), dp(ctx, 10), dp(ctx, 10));
        tv.setClickable(true);
        tv.setFocusable(true);
        touchBackground(tv);
        tv.setOnClickListener(click);
        return tv;
    }

    /** Linha tocável de lista: título e subtítulo opcional, só texto. */
    static View row(Context ctx, String title, String subtitle,
                    View.OnClickListener click) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(ctx, 52));
        row.setPadding(dp(ctx, 14), dp(ctx, 8), dp(ctx, 14), dp(ctx, 8));
        touchBackground(row);
        row.setClickable(click != null);
        row.setFocusable(click != null);
        if (click != null) {
            row.setOnClickListener(click);
        }
        row.setContentDescription(subtitle == null || subtitle.isEmpty()
                ? title : title + ", " + subtitle);
        TextView titleView = text(ctx, title, 16, textColor(ctx), false);
        titleView.setMaxLines(2);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(titleView);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = text(ctx, subtitle, 13, mutedColor(ctx), false);
            sub.setMaxLines(2);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            sub.setPadding(0, dp(ctx, 1), 0, 0);
            row.addView(sub);
        }
        return row;
    }

    /** Campo de texto padrão do tema (formulário de site, prompt). */
    static EditText field(Context ctx, String hint, String value,
                          int inputType) {
        EditText e = new EditText(ctx);
        e.setHint(hint);
        e.setText(value == null ? "" : value);
        e.setSingleLine(true);
        e.setInputType(inputType);
        e.setTextSize(16);
        e.setSelection(e.getText().length());
        return e;
    }

    static void toast(Context ctx, String msg) {
        if (ctx != null && msg != null && !msg.isEmpty()) {
            try {
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {
                // Activity já morta: aviso curto não vale um crash.
            }
        }
    }

    /**
     * Soma os insets das barras do sistema ao padding da vista raiz.
     * Com targetSdk 36 o Android força edge-to-edge e o conteúdo iria
     * para baixo da barra de status/navegação; quando a janela já
     * reserva esse espaço, os insets chegam zerados e nada muda.
     */
    static void applySystemBarPadding(final View root) {
        final int baseL = root.getPaddingLeft();
        final int baseT = root.getPaddingTop();
        final int baseR = root.getPaddingRight();
        final int baseB = root.getPaddingBottom();
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int l, t, r, b;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars());
                l = bars.left;
                t = bars.top;
                r = bars.right;
                b = bars.bottom;
            } else {
                l = insets.getSystemWindowInsetLeft();
                t = insets.getSystemWindowInsetTop();
                r = insets.getSystemWindowInsetRight();
                b = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(baseL + l, baseT + t, baseR + r, baseB + b);
            return insets;
        });
        root.requestApplyInsets();
    }

    // --- Diálogos -------------------------------------------------------------

    /** Uma opção de diálogo: título, subtítulo e ação. */
    static final class Option {
        final String title;
        final String subtitle;
        final Runnable action;

        Option(String title, String subtitle, Runnable action) {
            this.title = title;
            this.subtitle = subtitle;
            this.action = action;
        }
    }

    /**
     * Diálogo de opções em lista de texto: tocar numa opção fecha o
     * diálogo e executa a ação. Substitui a janela flutuante do
     * GaleriaV (FloatingWindow) por um AlertDialog do sistema.
     */
    static void options(Activity activity, String title,
                        List<Option> options) {
        if (activity == null || activity.isFinishing()
                || options == null || options.isEmpty()) {
            return;
        }
        LinearLayout col = new LinearLayout(activity);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(0, dp(activity, 6), 0, dp(activity, 6));
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(col, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(title)
                .setView(scroll)
                .setNegativeButton("Fechar", null)
                .create();
        for (final Option opt : options) {
            col.addView(row(activity, opt.title, opt.subtitle, v -> {
                dialog.dismiss();
                if (opt.action != null) {
                    opt.action.run();
                }
            }));
        }
        dialog.show();
    }

    /** Confirmação simples com ação destrutiva rotulada. */
    static void confirm(Activity activity, String title, String message,
                        String confirmLabel, Runnable onConfirm) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        new AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage(message)
                .setNegativeButton("Cancelar", null)
                .setPositiveButton(confirmLabel, (d, w) -> {
                    if (onConfirm != null) {
                        onConfirm.run();
                    }
                })
                .show();
    }
}
