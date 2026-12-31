package com.victor.galeriav.sites;

/**
 * Uma imagem registrada pela leitura da tela de um site, já na maior
 * qualidade que o site oferece (o upgrade de URL acontece na coleta).
 * Modelo puro, sem Android. Portado do GaleriaV (domain/CollectedImage).
 */
public final class CollectedImage {

    /** Endereço da imagem, já promovido para a melhor qualidade conhecida. */
    public final String url;

    /** Página onde a imagem foi lida (pode ser vazia). */
    public final String pageUrl;

    public CollectedImage(String url, String pageUrl) {
        this.url = url == null ? "" : url;
        this.pageUrl = pageUrl == null ? "" : pageUrl;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof CollectedImage
                && url.equals(((CollectedImage) other).url);
    }

    @Override
    public int hashCode() {
        return url.hashCode();
    }

    @Override
    public String toString() {
        return url;
    }
}
