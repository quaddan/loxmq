/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

/**
 * JSON that a page resource writes into its page, inside a {@code <script>}
 * element (the {@code {name.raw}} values of the templates).
 *
 * <p>The JSON holds names that come from the Miniserver's structure file —
 * rooms, categories, controls, operating modes. Written as it is, a name
 * holding {@code </script>} would end the script there and the rest of the
 * JSON would be read as HTML.
 */
final class PageJson
{
    private PageJson()
    {
    }

    /**
     * {@code json} safe inside a script element: every {@code <} is written
     * as the escape {@code <}.
     *
     * <p>In JSON a {@code <} can only stand inside a string, where
     * {@code <} means the very same character: the data is unchanged for
     * the script that reads it. Without any {@code <} left, nothing in the
     * text can close the script element ({@code </script>}) or open an HTML
     * comment inside it ({@code <!--}).
     */
    static String forScript( String json )
    {
        return json.replace( "<", "\\u003c" );
    }
}
