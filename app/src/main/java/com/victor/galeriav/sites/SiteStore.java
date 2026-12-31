package com.victor.galeriav.sites;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;


import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Persistência dos sites salvos e do estado de navegação de cada um
 * (última página, rolagem, bloqueio de anúncios) e da última pasta de
 * destino de download escolhida no seletor do sistema (SAF).
 *
 * <p>Arquivo próprio de SharedPreferences, separado das preferências
 * do Fossify: a lista de sites é JSON, o estado por site usa chaves
 * prefixadas pelo endereço, como no DrawingV (core/Store +
 * sites/SitesScreen) e no GaleriaV (data/SiteStore), de onde foi
 * portado. Escritas com apply(), seguras na UI.
 */
public final class SiteStore {

    private static final String FILE = "galeriav_sites";
    private static final String K_SITES = "sites_json";
    private static final String K_DOWNLOAD_TREE = "download_tree_uri";
    private static final String K_DOWNLOAD_LABEL = "download_folder_label";

    /** Teto de sites salvos (mesmo do DrawingV). */
    public static final int MAX_SITES = 200;

    private static volatile SiteStore instance;

    private final SharedPreferences sp;

    public SiteStore(Context context) {
        Context app = context.getApplicationContext();
        this.sp = (app != null ? app : context)
                .getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /** Instância única do processo. */
    public static SiteStore get(Context context) {
        SiteStore local = instance;
        if (local == null) {
            synchronized (SiteStore.class) {
                local = instance;
                if (local == null) {
                    local = new SiteStore(context);
                    instance = local;
                }
            }
        }
        return local;
    }

    // --- Lista de sites -------------------------------------------------------

    /** Sites salvos, na ordem escolhida pelo usuário. */
    public List<SiteItem> sites() {
        List<SiteItem> out = new ArrayList<>();
        String raw = sp.getString(K_SITES, "");
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                String url = cleanUrl(o.optString("url", ""));
                if (url.isEmpty()) {
                    continue;
                }
                boolean dup = false;
                for (SiteItem s : out) {
                    if (s.url.equals(url)) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    out.add(new SiteItem(url, o.optString("name", ""),
                            o.optBoolean("adblock", true),
                            o.optLong("added", 0L)));
                }
            }
        } catch (Exception ignored) {
            // JSON ilegível não derruba a tela: volta lista vazia e a
            // próxima gravação substitui o conteúdo quebrado.
        }
        return out;
    }

    private void saveSites(List<SiteItem> sites) {
        try {
            JSONArray arr = new JSONArray();
            for (SiteItem s : sites) {
                JSONObject o = new JSONObject();
                o.put("url", s.url);
                o.put("name", s.name);
                o.put("adblock", s.adBlock);
                o.put("added", s.addedAtMs);
                arr.put(o);
            }
            sp.edit().putString(K_SITES, arr.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /**
     * Salva um site novo. Devolve o item criado, o já existente se o
     * endereço já estava salvo, ou {@code null} se o endereço é inválido
     * ou o teto de sites foi atingido.
     */
    public SiteItem addSite(String rawUrl, String name) {
        String url = cleanUrl(rawUrl);
        if (url.isEmpty()) {
            return null;
        }
        List<SiteItem> sites = sites();
        for (SiteItem s : sites) {
            if (s.url.equals(url)) {
                return s;
            }
        }
        if (sites.size() >= MAX_SITES) {
            return null;
        }
        SiteItem item = new SiteItem(url, name, true, System.currentTimeMillis());
        sites.add(item);
        saveSites(sites);
        return item;
    }

    /** Substitui um site (renomear, editar endereço, ligar/desligar anúncios). */
    public void updateSite(SiteItem updated) {
        if (updated == null) {
            return;
        }
        List<SiteItem> sites = sites();
        for (int i = 0; i < sites.size(); i++) {
            if (sites.get(i).url.equals(updated.url)) {
                sites.set(i, updated);
                saveSites(sites);
                return;
            }
        }
    }

    /**
     * Troca o endereço de um site mantendo posição e nome. Se o endereço
     * novo já existir, o antigo sai (sem duplicar). Devolve o item final
     * ou {@code null} se o endereço novo é inválido.
     */
    public SiteItem changeUrl(String oldUrl, String rawNewUrl, String name) {
        String newUrl = cleanUrl(rawNewUrl);
        if (newUrl.isEmpty()) {
            return null;
        }
        List<SiteItem> sites = sites();
        int pos = -1;
        SiteItem old = null;
        for (int i = 0; i < sites.size(); i++) {
            if (sites.get(i).url.equals(oldUrl)) {
                pos = i;
                old = sites.get(i);
            }
        }
        if (newUrl.equals(oldUrl)) {
            SiteItem same = new SiteItem(newUrl, name,
                    old != null && old.adBlock,
                    old != null ? old.addedAtMs : System.currentTimeMillis());
            if (pos >= 0) {
                sites.set(pos, same);
                saveSites(sites);
            }
            return same;
        }
        // Remove uma eventual cópia do endereço novo e o antigo.
        for (int i = sites.size() - 1; i >= 0; i--) {
            if (sites.get(i).url.equals(newUrl)) {
                sites.remove(i);
                if (i < pos) {
                    pos--;
                }
            }
        }
        SiteItem item = new SiteItem(newUrl, name,
                old == null || old.adBlock,
                old != null ? old.addedAtMs : System.currentTimeMillis());
        if (pos >= 0 && pos < sites.size()
                && sites.get(pos).url.equals(oldUrl)) {
            sites.set(pos, item);
        } else {
            sites.remove(old);
            sites.add(Math.max(0, Math.min(pos < 0 ? sites.size() : pos,
                    sites.size())), item);
        }
        saveSites(sites);
        clearState(oldUrl);
        return item;
    }

    /** Exclui o site e o estado de navegação dele. */
    public void removeSite(String url) {
        List<SiteItem> sites = sites();
        for (int i = sites.size() - 1; i >= 0; i--) {
            if (sites.get(i).url.equals(url)) {
                sites.remove(i);
            }
        }
        saveSites(sites);
        clearState(url);
    }

    /** Move o site uma posição para cima (-1) ou para baixo (+1). */
    public void moveSite(String url, int delta) {
        List<SiteItem> sites = sites();
        for (int i = 0; i < sites.size(); i++) {
            if (sites.get(i).url.equals(url)) {
                int j = i + delta;
                if (j < 0 || j >= sites.size()) {
                    return;
                }
                SiteItem tmp = sites.get(i);
                sites.set(i, sites.get(j));
                sites.set(j, tmp);
                saveSites(sites);
                return;
            }
        }
    }

    // --- Estado de navegação por site -----------------------------------------

    /** Última página aberta dentro do site; "" = abrir no endereço salvo. */
    public String lastUrl(String siteUrl) {
        String v = sp.getString("lasturl:" + siteUrl, "");
        return v == null ? "" : v;
    }

    /** Rolagem salva de uma página do site (pixels da WebView). */
    public int scrollY(String pageUrl) {
        return sp.getInt("scroll:" + pageUrl, 0);
    }

    /** Grava última página + rolagem (retorno sem perder o caminho). */
    public void saveNavState(String siteUrl, String pageUrl, int scrollY) {
        if (siteUrl == null || siteUrl.isEmpty()) {
            return;
        }
        SharedPreferences.Editor e = sp.edit();
        if (pageUrl != null && !pageUrl.isEmpty()) {
            e.putString("lasturl:" + siteUrl, pageUrl);
            e.putInt("scroll:" + pageUrl, Math.max(0, scrollY));
        }
        e.apply();
    }

    /** Grava só a rolagem de uma página (chamado com respiro durante a rolagem). */
    public void saveScroll(String pageUrl, int scrollY) {
        if (pageUrl == null || pageUrl.isEmpty()) {
            return;
        }
        sp.edit().putInt("scroll:" + pageUrl, Math.max(0, scrollY)).apply();
    }

    private void clearState(String siteUrl) {
        if (siteUrl == null) {
            return;
        }
        SharedPreferences.Editor e = sp.edit()
                .remove("lasturl:" + siteUrl)
                .remove("scroll:" + siteUrl);
        // A rolagem é gravada por página; a da última página conhecida
        // sai junto (as de páginas antigas são inteiros pequenos e
        // ficam, como no GaleriaV).
        String last = lastUrl(siteUrl);
        if (!last.isEmpty()) {
            e.remove("scroll:" + last);
        }
        e.apply();
    }

    // --- Pasta de destino do download ------------------------------------------

    /** Última pasta SAF escolhida (interna/SD); {@code null} se nenhuma. */
    public Uri downloadTreeUri() {
        String raw = sp.getString(K_DOWNLOAD_TREE, "");
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            return Uri.parse(raw);
        } catch (Exception e) {
            return null;
        }
    }

    /** Nome amigável da última pasta de destino. */
    public String downloadFolderLabel() {
        String v = sp.getString(K_DOWNLOAD_LABEL, "");
        return v == null ? "" : v;
    }

    public void saveDownloadFolder(Uri treeUri, String label) {
        sp.edit()
                .putString(K_DOWNLOAD_TREE, treeUri == null ? "" : treeUri.toString())
                .putString(K_DOWNLOAD_LABEL, label == null ? "" : label)
                .apply();
    }

    // --- Endereço ---------------------------------------------------------------

    /**
     * Limpa e valida um endereço digitado/colado. Devolve "" se inválido:
     * sem esquema estranho (javascript:, file:, data:, intent:), o domínio
     * precisa existir e ter ponto (ou ser localhost). Sem esquema, assume
     * https. Remove parâmetros de rastreio comuns. Regra do DrawingV
     * (sites/SitesScreen.cleanUrl).
     */
    public static String cleanUrl(String u) {
        if (u == null) {
            return "";
        }
        u = u.trim();
        int sp = u.indexOf(' ');
        if (sp > 0) {
            u = u.substring(0, sp);
        }
        if (u.isEmpty()) {
            return "";
        }
        for (int i = 0; i < u.length(); i++) {
            char ch = u.charAt(i);
            if (ch <= 32 || ch == '<' || ch == '>' || ch == '"' || ch == '\'') {
                return "";
            }
        }
        if (u.startsWith("//")) {
            u = "https:" + u;
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^([A-Za-z][A-Za-z0-9+.-]*):").matcher(u);
        if (m.find()) {
            String scheme = m.group(1).toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) {
                return "";
            }
            if (!u.substring(m.end()).startsWith("//")) {
                return "";
            }
        } else {
            u = "https://" + u;
        }
        String host = SiteItem.hostOf(u);
        if (host.isEmpty()) {
            return "";
        }
        if (host.contains(":")) {
            return u; // IPv6 entre colchetes
        }
        if (!host.equals("localhost") && !host.contains(".")) {
            return "";
        }
        if (host.startsWith(".") || host.endsWith(".") || host.contains("..")) {
            return "";
        }
        for (String label : host.split("\\.")) {
            if (label.isEmpty() || label.startsWith("-") || label.endsWith("-")
                    || !label.matches("[A-Za-z0-9_-]+")) {
                return "";
            }
        }
        // Porta, se houver, precisa ser número válido.
        String authority = u.substring(u.indexOf("://") + 3);
        int end = authority.length();
        for (char ch : new char[]{'/', '?', '#'}) {
            int at = authority.indexOf(ch);
            if (at >= 0 && at < end) {
                end = at;
            }
        }
        authority = authority.substring(0, end);
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            authority = authority.substring(at + 1);
        }
        if (!authority.startsWith("[")) {
            int colon = authority.indexOf(':');
            if (colon >= 0) {
                String port = authority.substring(colon + 1);
                try {
                    int p = Integer.parseInt(port);
                    if (p < 1 || p > 65535) {
                        return "";
                    }
                } catch (Exception e) {
                    return "";
                }
            }
        }
        u = u.replaceAll("([?&])(utm_[^=&]+|fbclid|igshid|si)=[^&]*&?", "$1")
                .replaceAll("[?&]$", "");
        return u;
    }
}
