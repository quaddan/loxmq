/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.util;

import com.quaddan.iot.loxmq.config.LoxoneConfig;
import io.quarkus.arc.Arc;
import io.quarkus.qute.TemplateGlobal;

import java.util.Locale;

/**
 * Qute globals available to every (checked) template.
 *
 * <h3>{@code defaultTheme}</h3>
 * The operator-configured default UI theme
 * ({@code loxone.management.default-theme}: {@code auto|light|dark}), lower-cased
 * and injected into each page's {@code <html data-default-theme=…>} so
 * {@code js/theme.js} can apply it synchronously, before the first paint, for a
 * browser that has no per-user preference yet. Read through the typed
 * {@link LoxoneConfig} mapping so the {@code @WithDefault("auto")} lives in one
 * place.
 *
 * <h3>{@code cacheBust}</h3>
 * A per-build token appended as {@code ?v=<cacheBust>} to the static JS the
 * pages load ({@code /js/i18n.js}). Those assets are served with
 * {@code Cache-Control: public, immutable, max-age=86400}, so without a
 * changing URL a browser keeps the previous copy for up to a day — which,
 * after a release that adds i18n keys, shows raw keys (e.g. {@code
 * commands.panelTitle}) until the cache expires or the user hard-refreshes.
 *
 * <p>The value is computed once when this class is initialised — at native
 * image build time (or JVM class-load), i.e. once per build/deploy — so each
 * deployed binary advertises a distinct URL and the browser fetches the fresh
 * asset exactly when (and only when) it actually changed.
 */
public final class TemplateGlobals
{
    private TemplateGlobals()
    {
    }

    @TemplateGlobal
    public static final String cacheBust = Long.toHexString( System.currentTimeMillis() );

    @TemplateGlobal
    public static boolean homeAssistantPageVisible()
    {
        return Arc.container().instance( LoxoneConfig.class ).get().management().homeAssistantPageVisible();
    }

    /**
     * {@code loxone.management.default-theme} as a lower-case {@code auto} /
     * {@code light} / {@code dark} string for {@code <html data-default-theme=…>}.
     */
    @TemplateGlobal
    public static String defaultTheme()
    {
        return Arc.container().instance( LoxoneConfig.class ).get()
                  .management().defaultTheme().name().toLowerCase( Locale.ROOT );
    }
}
