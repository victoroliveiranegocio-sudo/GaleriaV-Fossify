package com.victor.galeriav.sites;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Lista de sites salvos — ponto de entrada público do módulo de
 * Sites (o menu do Fossify abre esta Activity; o manifesto declara
 * esta, {@link SiteBrowserActivity} e {@link ImagePickerActivity}).
 *
 * <p>Salvar sites de qualquer tipo (redes sociais, Pinterest, Google
 * Imagens, +18, outros), abrir no navegador interno, renomear,
 * editar endereço, mover, ligar/desligar o bloqueio de anúncios por
 * site e excluir. Adaptado da tela de Sites do GaleriaV
 * (ui/sites/SitesScreen), que veio do DrawingV, com visual simples
 * em listas/texto seguindo o tema do Fossify.</p>
 */
public final class SitesActivity extends Activity {

    private LinearLayout content;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("Sites");
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int pad = SitesUi.dp(this, 18);
        content.setPadding(pad, SitesUi.dp(this, 20), pad, SitesUi.dp(this, 24));
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        SitesUi.applySystemBarPadding(scroll);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Reconstrói ao voltar (site editado/excluído no navegador,
        // bloqueio alternado, download em andamento).
        buildList();
    }

    private void buildList() {
        content.removeAllViews();
        SiteStore store = SiteStore.get(this);
        List<SiteItem> sites = store.sites();
        int text = SitesUi.textColor(this);
        int muted = SitesUi.mutedColor(this);

        content.addView(SitesUi.text(this, "Sites", 28, text, true));
        TextView subtitle = SitesUi.text(this,
                "Seus sites dentro da galeria, com leitura e download de imagens",
                14, muted, false);
        subtitle.setPadding(0, SitesUi.dp(this, 2), 0, SitesUi.dp(this, 14));
        content.addView(subtitle);

        // Download em andamento: progresso resumido e cancelamento,
        // mesmo se a janela de progresso já foi fechada.
        DownloadQueue queue = DownloadQueue.get(this);
        if (queue.isBusy()) {
            content.addView(SitesUi.row(this,
                    "Baixando imagens… " + queue.pendingCount()
                            + " restante(s)",
                    "Toque para cancelar o download",
                    v -> SitesUi.confirm(this, "Cancelar download",
                            "Parar o lote em andamento e descartar os "
                                    + "aguardando? O que já baixou fica.",
                            "Cancelar download", () -> {
                                DownloadQueue.get(this).cancel();
                                SitesUi.toast(this, "Download cancelado");
                                buildList();
                            })));
        }

        content.addView(SitesUi.row(this, "Salvar site",
                "Rede social, Pinterest, Google Imagens, +18, qualquer um",
                v -> siteForm(null)));

        if (sites.isEmpty()) {
            TextView msg = SitesUi.text(this,
                    "Nenhum site salvo ainda. Salve um endereço e ele abre "
                            + "aqui dentro, sem sair do aplicativo — dá para "
                            + "ler as imagens da tela ao rolar e baixar na "
                            + "melhor qualidade.",
                    14.5f, SitesUi.withAlpha(text, 0.85f), false);
            msg.setLineSpacing(0f, 1.3f);
            msg.setPadding(SitesUi.dp(this, 14), SitesUi.dp(this, 12),
                    SitesUi.dp(this, 14), SitesUi.dp(this, 12));
            content.addView(msg);
        } else {
            TextView label = SitesUi.text(this, "SITES SALVOS", 12, muted, true);
            label.setLetterSpacing(0.14f);
            label.setPadding(SitesUi.dp(this, 14), SitesUi.dp(this, 18), 0,
                    SitesUi.dp(this, 8));
            content.addView(label);
            for (SiteItem site : sites) {
                content.addView(siteRow(site));
            }
            TextView hint = SitesUi.text(this,
                    "Toque para abrir · segure para renomear, editar, mover ou excluir",
                    12.5f, SitesUi.withAlpha(text, 0.5f), false);
            hint.setPadding(SitesUi.dp(this, 14), SitesUi.dp(this, 10), 0, 0);
            content.addView(hint);
        }
    }

    private View siteRow(final SiteItem site) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(SitesUi.dp(this, 62));
        row.setPadding(SitesUi.dp(this, 14), SitesUi.dp(this, 8),
                SitesUi.dp(this, 14), SitesUi.dp(this, 8));
        SitesUi.touchBackground(row);
        row.setClickable(true);
        row.setFocusable(true);
        row.setContentDescription(site.label() + ", " + site.host());
        row.setOnClickListener(v -> openSite(site));
        row.setOnLongClickListener(v -> {
            siteOptions(site);
            return true;
        });

        // Favicon do site; enquanto não carrega (ou se o site não
        // tem), a inicial do nome em texto no acento.
        FrameLayout badge = new FrameLayout(this);
        String initial = site.label() == null || site.label().isEmpty()
                ? "S" : site.label().substring(0, 1).toUpperCase();
        TextView glyph = SitesUi.text(this, initial, 17,
                SitesUi.accentColor(this), true);
        glyph.setGravity(Gravity.CENTER);
        badge.addView(glyph, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        ImageView favicon = new ImageView(this);
        favicon.setScaleType(ImageView.ScaleType.CENTER_CROP);
        SitesUi.clipRounded(favicon, 10f);
        badge.addView(favicon, new FrameLayout.LayoutParams(
                SitesUi.dp(this, 34), SitesUi.dp(this, 34), Gravity.CENTER));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                SitesUi.dp(this, 40), SitesUi.dp(this, 40));
        badgeLp.rightMargin = SitesUi.dp(this, 10);
        row.addView(badge, badgeLp);
        if (!site.host().isEmpty()) {
            FaviconLoader.load(this, site.host(), favicon, glyph);
        }

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView name = SitesUi.text(this, site.label(), 16,
                SitesUi.textColor(this), false);
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(name);
        TextView sub = SitesUi.text(this,
                site.host() + (site.adBlock ? "" : " · anúncios liberados"),
                13, SitesUi.mutedColor(this), false);
        sub.setMaxLines(1);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(sub);
        row.addView(texts, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    private void openSite(SiteItem site) {
        Intent intent = new Intent(this, SiteBrowserActivity.class);
        intent.putExtra(SiteBrowserActivity.EXTRA_SITE_URL, site.url);
        startActivity(intent);
    }

    /** Opções de um site salvo (segurar na lista). */
    private void siteOptions(final SiteItem site) {
        final SiteStore store = SiteStore.get(this);
        List<SitesUi.Option> options = new ArrayList<>();
        options.add(new SitesUi.Option("Abrir site", site.url,
                () -> openSite(site)));
        options.add(new SitesUi.Option("Renomear / editar endereço", null,
                () -> siteForm(site)));
        options.add(new SitesUi.Option("Copiar link", null, () -> {
            ClipboardManager cm = (ClipboardManager)
                    getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("link", site.url));
            }
            SitesUi.toast(this, "Link copiado");
        }));
        options.add(new SitesUi.Option("Abrir no navegador do aparelho", null,
                () -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW,
                                Uri.parse(site.url)));
                    } catch (Exception e) {
                        SitesUi.toast(this, "Sem navegador no aparelho");
                    }
                }));
        options.add(new SitesUi.Option("Mover para cima", null, () -> {
            store.moveSite(site.url, -1);
            buildList();
        }));
        options.add(new SitesUi.Option("Mover para baixo", null, () -> {
            store.moveSite(site.url, 1);
            buildList();
        }));
        options.add(new SitesUi.Option(site.adBlock
                        ? "Anúncios bloqueados: sim"
                        : "Anúncios bloqueados: não",
                "Toque para " + (site.adBlock ? "desligar" : "ligar")
                        + " neste site",
                () -> {
                    store.updateSite(site.withAdBlock(!site.adBlock));
                    buildList();
                }));
        options.add(new SitesUi.Option("Excluir site", null, () ->
                SitesUi.confirm(this, "Excluir site",
                        "Excluir “" + site.label() + "” dos sites salvos? "
                                + "A página onde você estava neste site "
                                + "também sai do navegador interno.",
                        "Excluir", () -> {
                            RetainedBrowser.destroy(site.url);
                            store.removeSite(site.url);
                            SitesUi.toast(this, "Site excluído");
                            buildList();
                        })));
        SitesUi.options(this, site.label(), options);
    }

    /** Diálogo de salvar site novo ou editar um existente. */
    private void siteForm(final SiteItem editing) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int pad = SitesUi.dp(this, 20);
        col.setPadding(pad, SitesUi.dp(this, 4), pad, 0);

        final EditText nameField = SitesUi.field(this,
                "Nome (opcional)", editing == null ? "" : editing.name,
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        col.addView(nameField, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        final EditText urlField = SitesUi.field(this,
                "Endereço do site (ex.: pinterest.com)",
                editing == null ? "" : editing.url,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        LinearLayout.LayoutParams urlLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        urlLp.topMargin = SitesUi.dp(this, 10);
        col.addView(urlField, urlLp);

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(editing == null ? "Salvar site" : "Editar site")
                .setView(col)
                .setNegativeButton("Cancelar", null)
                .setPositiveButton(editing == null
                        ? "Salvar" : "Salvar alterações", null)
                .create();
        dialog.setOnShowListener(d -> dialog
                .getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    // Endereço inválido avisa sem fechar o diálogo,
                    // para corrigir sem redigitar.
                    String name = nameField.getText().toString().trim();
                    String raw = urlField.getText().toString();
                    SiteStore store = SiteStore.get(this);
                    if (editing == null) {
                        SiteItem saved = store.addSite(raw, name);
                        if (saved == null) {
                            SitesUi.toast(this,
                                    SiteStore.cleanUrl(raw).isEmpty()
                                            ? "Endereço inválido"
                                            : "Limite de " + SiteStore.MAX_SITES
                                                    + " sites salvos");
                            return;
                        }
                        SitesUi.toast(this, "Site salvo");
                    } else {
                        SiteItem changed = store.changeUrl(
                                editing.url, raw, name);
                        if (changed == null) {
                            SitesUi.toast(this, "Endereço inválido");
                            return;
                        }
                        if (!changed.url.equals(editing.url)) {
                            // Endereço novo: o navegador do antigo morre.
                            RetainedBrowser.destroy(editing.url);
                            RetainedBrowser.destroy(changed.url);
                        }
                        SitesUi.toast(this, "Site atualizado");
                    }
                    dialog.dismiss();
                    buildList();
                }));
        dialog.show();
        // Foco no endereço ao salvar site novo.
        if (editing == null) {
            urlField.requestFocus();
        }
    }
}
