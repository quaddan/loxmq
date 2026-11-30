/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The web interface must work on a network without internet access, and the
 * operator's browser must not contact any third party: every script, style,
 * font and image comes from loxmq itself.
 *
 * <p>This test reads the page templates and the static web files and fails as
 * soon as one of them names an address outside loxmq. It guards the promise
 * made in {@code SECURITY.md} ("What leaves your network").
 *
 * <p>If a plain hyperlink to an external site is ever wanted (a link the user
 * clicks, nothing loaded automatically), add its exact address to
 * {@link #ALLOWED} — on purpose, one address at a time.
 */
@DisplayName( "Web pages — nothing is loaded from outside loxmq" )
class WebPagesLoadNothingExternalTest
{
    private static final Path RESOURCES = Path.of( System.getProperty( "basedir", "" ), "src", "main", "resources" );

    private static final List< Path > ROOTS = List.of( RESOURCES.resolve( "templates" ),
                                                       RESOURCES.resolve( Path.of( "META-INF", "resources" ) ) );

    private static final List< String > TEXT_FILES = List.of( ".html", ".js", ".css", ".svg", ".json" );

    /** An absolute address: {@code http://host…} or {@code https://host…}. */
    private static final Pattern ABSOLUTE = Pattern.compile( "(?i)https?://[^\\s\"'<>)]+" );

    /** An address without scheme ({@code //host/…}) where the browser would load it. */
    private static final Pattern SCHEMELESS = Pattern.compile(
            "(?i)(?:(?:src|href|action|poster|data)\\s*=\\s*[\"']?|url\\(\\s*[\"']?|@import\\s+[\"'])(//[^\\s\"'<>)]+)" );

    /**
     * Addresses that are identifiers, never fetched: the XML namespaces used
     * by the SVG images (also inside the inline icons of the style sheets).
     */
    private static final List< String > ALLOWED = List.of( "http://www.w3.org/2000/svg",
                                                           "http://www.w3.org/1999/xlink",
                                                           "http://www.w3.org/1999/xhtml" );

    @Test
    @DisplayName( "no template and no static file names an external address" )
    void noExternalAddress() throws IOException
    {
        List< Path > files = webFiles();

        // Guard against a silently empty scan (wrong working directory, moved folders).
        assertThat( files ).as( "web files found under %s", RESOURCES ).hasSizeGreaterThanOrEqualTo( 10 );
        assertThat( files ).as( "the dashboard template is part of the scan" )
                           .anyMatch( p -> p.endsWith( Path.of( "DashboardResource", "dashboard.html" ) ) );

        List< String > offenders = new ArrayList<>();
        for ( Path file : files )
        {
            List< String > lines = Files.readAllLines( file, StandardCharsets.UTF_8 );
            for ( int i = 0; i < lines.size(); i++ )
            {
                for ( String address : externalAddresses( lines.get( i ) ) )
                {
                    offenders.add( RESOURCES.relativize( file ) + ":" + ( i + 1 ) + "  " + address );
                }
            }
        }

        assertThat( offenders )
                .as( "the web interface must load nothing from outside loxmq (see SECURITY.md, \"What leaves your network\")" )
                .isEmpty();
    }

    @Test
    @DisplayName( "the check itself recognises the usual ways of loading something external" )
    void detectorRecognisesExternalAddresses()
    {
        assertThat( externalAddresses( "<script src=\"https://cdn.example.org/lib.js\"></script>" ) )
                .containsExactly( "https://cdn.example.org/lib.js" );
        assertThat( externalAddresses( "<link rel=\"stylesheet\" href='//fonts.example.org/css?family=X'>" ) )
                .containsExactly( "//fonts.example.org/css?family=X" );
        assertThat( externalAddresses( "@import url(http://example.org/a.css);" ) )
                .containsExactly( "http://example.org/a.css" );
        assertThat( externalAddresses( "background: url( '//img.example.org/a.png' );" ) )
                .containsExactly( "//img.example.org/a.png" );
        assertThat( externalAddresses( "fetch('https://api.example.org/v1/x')" ) )
                .containsExactly( "https://api.example.org/v1/x" );

        // Not external: local paths, namespaces, comments, protocol-less text.
        assertThat( externalAddresses( "<script src=\"/js/i18n.js?v=3\"></script>" ) ).isEmpty();
        assertThat( externalAddresses( "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 24 24\">" ) ).isEmpty();
        assertThat( externalAddresses( "url(\"data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg'%3E\")" ) ).isEmpty();
        assertThat( externalAddresses( "var x = 1; // a comment" ) ).isEmpty();
        assertThat( externalAddresses( "fetch('/api/v1/state')" ) ).isEmpty();
    }

    private static List< String > externalAddresses( String line )
    {
        List< String > found = new ArrayList<>();
        Matcher absolute = ABSOLUTE.matcher( line );
        while ( absolute.find() )
        {
            String address = absolute.group();
            if ( ALLOWED.stream().noneMatch( address::startsWith ) )
            {
                found.add( address );
            }
        }
        Matcher schemeless = SCHEMELESS.matcher( line );
        while ( schemeless.find() )
        {
            found.add( schemeless.group( 1 ) );
        }
        return found;
    }

    private static List< Path > webFiles() throws IOException
    {
        List< Path > files = new ArrayList<>();
        for ( Path root : ROOTS )
        {
            try ( Stream< Path > walk = Files.walk( root ) )
            {
                walk.filter( Files::isRegularFile )
                    .filter( p -> TEXT_FILES.stream().anyMatch( p.getFileName().toString()::endsWith ) )
                    .sorted()
                    .forEach( files::add );
            }
        }
        return files;
    }
}
