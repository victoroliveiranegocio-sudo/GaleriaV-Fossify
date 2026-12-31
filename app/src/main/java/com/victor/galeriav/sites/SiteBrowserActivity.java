package com.victor.galeriav.sites;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/**
 * Navegador interno de um site salvo: hospeda a WebView retida do
 * {@link RetainedBrowser} (mesma página/histórico/rolagem/login ao
 * sair e voltar enquanto o processo vive) e liga os três caminhos
 * de download — segurar numa imagem, pausar a leitura, baixar tudo
 * o que a rolagem registrou — à escolha de destino
 * ({@link DownloadFlow}) e à seleção manual
 * ({@link ImagePickerActivity}).
 *
 * <p>Entrada: extra {@link #EXTRA_SITE_URL} com o endereço salvo.
 * Declarada no manifesto pelo lote de integração, junto de
 * {@link SitesActivity} e {@link ImagePickerActivity}.</p>
 */
public final class SiteBrowserActivity extends Activity {

    /** Endereço do site salvo a abrir (chave no {@link SiteStore}). */
    public static final String EXTRA_SITE_URL =
            "com.victor.galeriav.sites.EXTRA_SITE_URL";

    private String siteUrl = "";
    private View browserRoot;
    /** OnBackInvokedCallback (API 33+), guardado como Object p/ API < 33. */
    private Object backCallback;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String extra = getIntent() != null
                ? getIntent().getStringExtra(EXTRA_SITE_URL) : null;
        siteUrl = extra == null ? "" : extra;
        SiteItem site = findSite(siteUrl);
        if (site == null) {
            SitesUi.toast(this, "Site não encontrado nos salvos");
            finish();
            return;
        }
        setTitle(site.label());
        browserRoot = RetainedBrowser.open(this, site, callback());
        if (browserRoot == null) {
            // WebView quebrada/indisponível: reserva com saída, nunca crash.
            setContentView(browserFallback(site));
            return;
        }
        setContentView(browserRoot);
        registerBackCallback();
    }

    /**
     * Voltar do sistema: com predictive back (padrão no Android 15+
     * para targetSdk 35+), {@code onBackPressed} não é chamado; o
     * callback do framework é o caminho. Sem predictive back, vale
     * o {@code onBackPressed} abaixo. Os dois nunca disparam juntos.
     */
    private void registerBackCallback() {
        if (Build.VERSION.SDK_INT < 33) {
            return;
        }
        android.window.OnBackInvokedCallback callback = () -> {
            if (!RetainedBrowser.handleBack(siteUrl)) {
                finish();
            }
        };
        backCallback = callback;
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                callback);
    }

    private SiteItem findSite(String url) {
        if (url == null || url.isEmpty()) {
            return null;
        }
        for (SiteItem s : SiteStore.get(this).sites()) {
            if (s.url.equals(url)) {
                return s;
            }
        }
        // Endereço válido mas fora da lista (ex.: restaurado de um
        // estado antigo): abre mesmo assim, sem salvar.
        String clean = SiteStore.cleanUrl(url);
        return clean.isEmpty()
                ? null : new SiteItem(clean, "", true, 0L);
    }

    private RetainedBrowser.Callback callback() {
        return new RetainedBrowser.Callback() {
            @Override
            public void onExitToList() {
                finish();
            }

            @Override
            public void onPickImages(List<CollectedImage> images,
                                     Runnable afterDownload) {
                ImagePickerActivity.launch(
                        SiteBrowserActivity.this, images, afterDownload);
            }

            @Override
            public void onDownload(List<String> urls,
                                   Runnable afterDownload) {
                DownloadFlow.chooseFolder(SiteBrowserActivity.this, urls,
                        afterDownload, null);
            }
        };
    }

    @Override
    public void onBackPressed() {
        // Anda no histórico do site; sem histórico, sai para a lista.
        if (!RetainedBrowser.handleBack(siteUrl)) {
            super.onBackPressed();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode,
                                    Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        // Retorno do seletor de pasta de destino (SAF).
        DownloadFlow.handleActivityResult(this, requestCode, resultCode, data);
    }

    @Override
    protected void onDestroy() {
        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(
                    (android.window.OnBackInvokedCallback) backCallback);
            backCallback = null;
        }
        // Desanexa a vista retida para a próxima Activity poder
        // reanexá-la (o detach pausa a WebView e grava o ponto).
        if (browserRoot != null && browserRoot.getParent() instanceof ViewGroup) {
            ((ViewGroup) browserRoot.getParent()).removeView(browserRoot);
        }
        browserRoot = null;
        super.onDestroy();
    }

    private View browserFallback(final SiteItem site) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = SitesUi.dp(this, 24);
        col.setPadding(pad, SitesUi.dp(this, 40), pad, pad);
        SitesUi.applySystemBarPadding(col);
        TextView title = SitesUi.text(this,
                "Não consegui abrir o navegador aqui", 22,
                SitesUi.textColor(this), true);
        title.setGravity(Gravity.CENTER);
        col.addView(title);
        TextView sub = SitesUi.text(this, site.url, 14,
                SitesUi.mutedColor(this), false);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(0, SitesUi.dp(this, 8), 0, SitesUi.dp(this, 16));
        col.addView(sub);
        col.addView(SitesUi.action(this, "Abrir no navegador do aparelho",
                SitesUi.accentColor(this), true, v -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW,
                                Uri.parse(site.url)));
                    } catch (Exception e) {
                        SitesUi.toast(this, "Sem navegador no aparelho");
                    }
                }));
        col.addView(SitesUi.action(this, "Sites salvos",
                SitesUi.textColor(this), false, v -> finish()));
        return col;
    }
}
