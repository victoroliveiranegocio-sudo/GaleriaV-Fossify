package com.victor.galeriav.sites;

/**
 * Um site salvo pelo usuário (rede social, Pinterest, Google Imagens,
 * +18 ou qualquer outro). Modelo puro, sem Android: quem persiste é
 * {@link SiteStore} e quem desenha são as Activities deste pacote.
 * Portado do GaleriaV (domain/SiteItem), que veio do DrawingV.
 */
public final class SiteItem {

    /** Endereço limpo (http/https), chave única do site. */
    public final String url;

    /** Nome dado pelo usuário; vazio = mostrar o domínio. */
    public final String name;

    /** Bloqueio local de anúncios/rastreadores neste site (ligado por padrão). */
    public final boolean adBlock;

    /** Momento em que foi salvo (milissegundos desde a época). */
    public final long addedAtMs;

    public SiteItem(String url, String name, boolean adBlock, long addedAtMs) {
        this.url = url == null ? "" : url;
        this.name = name == null ? "" : name.trim();
        this.adBlock = adBlock;
        this.addedAtMs = addedAtMs;
    }

    /** Nome para mostrar: o dado pelo usuário ou o domínio do endereço. */
    public String label() {
        if (!name.isEmpty()) {
            return name;
        }
        String host = hostOf(url);
        return host.isEmpty() ? url : host;
    }

    /** Domínio do endereço ("www.pinterest.com" -> "www.pinterest.com"). */
    public String host() {
        return hostOf(url);
    }

    public SiteItem withName(String newName) {
        return new SiteItem(url, newName, adBlock, addedAtMs);
    }

    public SiteItem withUrl(String newUrl) {
        return new SiteItem(newUrl, name, adBlock, addedAtMs);
    }

    public SiteItem withAdBlock(boolean enabled) {
        return new SiteItem(url, name, enabled, addedAtMs);
    }

    /**
     * Extrai o domínio de um endereço, sem esquema, porta nem caminho.
     * Mesma regra do DrawingV (sites/SitesScreen.hostOf).
     */
    public static String hostOf(String u) {
        if (u == null) {
            return "";
        }
        String s = u.trim();
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            s = s.substring(scheme + 3);
        }
        int end = s.length();
        for (char ch : new char[]{'/', '?', '#'}) {
            int at = s.indexOf(ch);
            if (at >= 0 && at < end) {
                end = at;
            }
        }
        s = s.substring(0, end);
        int at = s.lastIndexOf('@');
        if (at >= 0) {
            s = s.substring(at + 1);
        }
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            return close > 0 ? s.substring(1, close) : "";
        }
        int colon = s.indexOf(':');
        if (colon >= 0) {
            s = s.substring(0, colon);
        }
        return s.toLowerCase(java.util.Locale.ROOT);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof SiteItem && url.equals(((SiteItem) other).url);
    }

    @Override
    public int hashCode() {
        return url.hashCode();
    }

    @Override
    public String toString() {
        return label() + " <" + url + ">";
    }
}
