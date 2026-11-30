/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Text from outside is made safe for HTML by one function, in one file
 * ({@code js/html.js}).
 *
 * <p>The pages build parts of their content from names and values that come
 * from the Miniserver, from MQTT or from a log file. Each page used to carry
 * its own copy of the escaping function, and the copies had drifted apart.
 * This test reads the sources: a page that escapes text loads the shared
 * file, and nobody defines the function a second time. Pure POJO test.
 *
 * <p>A script is written in its page, or is a file the page loads (the
 * Users page: {@code js/users.js}). For such a file — and for the style
 * sheets — the test also checks that it exists and that its address carries
 * the token of the build.
 */
@DisplayName( "Page scripts — one escaping function, loaded by every page that needs it" )
class PageScriptsTest
{
    private static final Path RESOURCES = Path.of( System.getProperty( "basedir", "" ), "src", "main", "resources" );
    private static final Path TEMPLATES = RESOURCES.resolve( "templates" );
    private static final Path STATIC    = RESOURCES.resolve( Path.of( "META-INF", "resources" ) );
    private static final Path SCRIPTS   = STATIC.resolve( "js" );
    private static final Path SHARED    = SCRIPTS.resolve( "html.js" );

    private static final Pattern USES_SHARED   = Pattern.compile( "\\b(?:escapeHtml|highlightHtml)\\s*\\(" );
    private static final Pattern OWN_COPY      = Pattern.compile( "function\\s+(?:escapeHtml|highlightHtml)\\b|(?:escapeHtml|highlightHtml)\\s*=\\s*(?:function|\\()" );

    /** A script of a page: written in the page (group 2), or a file the page loads ({@code src} in group 1). */
    private static final Pattern SCRIPT_TAG = Pattern.compile( "<script\\b([^>]*)>(.*?)</script>", Pattern.DOTALL );
    private static final Pattern SOURCE     = Pattern.compile( "\\bsrc=\"([^\"?]*)(\\?[^\"]*)?\"" );

    /** A style sheet a page loads: its address (group 1) and what follows the question mark (group 2). */
    private static final Pattern STYLE_LINK = Pattern.compile(
            "<link\\b[^>]*\\brel=\"stylesheet\"[^>]*\\bhref=\"([^\"?]*)(\\?[^\"]*)?\"" );

    /** A file of the program named by a page or a script: a script, a style, a picture, a menu in JSON. */
    private static final Pattern LOCAL_FILE = Pattern.compile(
            "[\"'](/(?:js|css|images)/[A-Za-z0-9_./\\-]+|/favicon\\.svg)(?:\\?[^\"']*)?[\"']" );

    @Test
    @DisplayName( "html.js defines escapeHtml and highlightHtml and escapes the five characters" )
    void sharedFileDefinesTheFunctions() throws IOException
    {
        String shared = Files.readString( SHARED, StandardCharsets.UTF_8 );

        assertThat( shared ).contains( "window.escapeHtml", "window.highlightHtml" );
        assertThat( shared ).contains( "'&amp;'", "'&lt;'", "'&gt;'", "'&quot;'", "'&#39;'" );
    }

    @Test
    @DisplayName( "a page that escapes text loads html.js before the script that does it — written in the page, or in a file" )
    void pagesLoadTheSharedFile() throws IOException
    {
        List< String > problems = new ArrayList<>();
        int            using    = 0;
        for ( Path page : files( TEMPLATES, ".html" ) )
        {
            SharedUse use = sharedUse( Files.readString( page, StandardCharsets.UTF_8 ), PageScriptsTest::textOf );
            if ( use.escapes() )
            {
                using++;
            }
            use.problems().forEach( problem -> problems.add( TEMPLATES.relativize( page ) + ": " + problem ) );
        }
        // Guard against a silently empty scan.
        assertThat( using ).as( "pages that escape text" ).isGreaterThanOrEqualTo( 4 );
        assertThat( problems ).isEmpty();
    }

    @Test
    @DisplayName( "the check reads the script files a page loads, and sees a shared file that comes too late" )
    void sharedFileCheckRecognisesTheForms()
    {
        String shared = "<script src=\"/js/html.js?v=1\"></script>";
        String inline = "<script>el.innerHTML = escapeHtml( name );</script>";
        String file   = "<script src=\"/js/users.js?v=1\"></script>";
        Function< String, String > files = address -> address.equals( "/js/users.js" ) ? "x = highlightHtml( a, b, c );" : "";

        assertThat( sharedUse( shared + inline, files ).problems() ).isEmpty();
        assertThat( sharedUse( shared + inline, files ).escapes() ).isTrue();
        assertThat( sharedUse( inline, files ).problems() ).as( "never loaded" ).hasSize( 1 );
        assertThat( sharedUse( inline + shared, files ).problems() ).as( "loaded after the script" ).hasSize( 1 );

        assertThat( sharedUse( shared + file, files ).problems() ).as( "the script is in a file" ).isEmpty();
        assertThat( sharedUse( shared + file, files ).escapes() ).isTrue();
        assertThat( sharedUse( file, files ).problems() ).as( "the file escapes text, nothing loads html.js" ).hasSize( 1 );
        assertThat( sharedUse( file + shared, files ).problems() ).as( "loaded after the file" ).hasSize( 1 );

        assertThat( sharedUse( "<script>var a = 1;</script>", files ).escapes() ).as( "a page that escapes nothing" ).isFalse();
        assertThat( USES_SHARED.matcher( textOf( "/js/users.js" ) ).find() ).as( "the real js/users.js escapes text" ).isTrue();
    }

    /** Whether a page escapes text, and what is wrong with the order of its scripts. */
    private record SharedUse( boolean escapes, List< String > problems )
    {
    }

    /**
     * Reads the scripts of {@code page} in their order. {@code fileText} gives
     * the text of a script file from its address ({@code /js/users.js}).
     */
    private static SharedUse sharedUse( String page, Function< String, String > fileText )
    {
        List< String > problems = new ArrayList<>();
        boolean        loaded   = false;
        boolean        escapes  = false;
        var            script   = SCRIPT_TAG.matcher( page );
        while ( script.find() )
        {
            var    source = SOURCE.matcher( script.group( 1 ) );
            String file   = source.find() ? source.group( 1 ) : null;
            if ( "/js/html.js".equals( file ) )
            {
                loaded = true;
                continue;
            }
            String body = file == null ? script.group( 2 ) : fileText.apply( file );
            if ( USES_SHARED.matcher( body ).find() )
            {
                escapes = true;
                if ( !loaded )
                {
                    problems.add( ( file == null ? "a script of the page" : file )
                                  + " uses escapeHtml / highlightHtml, and /js/html.js is not loaded before it" );
                }
            }
        }
        return new SharedUse( escapes, problems );
    }

    @Test
    @DisplayName( "every script, style, picture and menu a page names is a file of the program" )
    void everyFileAPageNamesExists() throws IOException
    {
        List< Path > sources = new ArrayList<>( files( TEMPLATES, ".html" ) );
        sources.addAll( files( SCRIPTS, ".js" ) );

        List< String > missing = new ArrayList<>();
        int            named   = 0;
        for ( Path source : sources )
        {
            var file = LOCAL_FILE.matcher( Files.readString( source, StandardCharsets.UTF_8 ) );
            while ( file.find() )
            {
                named++;
                if ( !Files.isRegularFile( STATIC.resolve( file.group( 1 ).substring( 1 ) ) ) )
                {
                    missing.add( RESOURCES.relativize( source ) + " names " + file.group( 1 ) );
                }
            }
        }
        // Guard against a silently empty scan.
        assertThat( named ).as( "files named by the pages and the scripts" ).isGreaterThanOrEqualTo( 30 );
        assertThat( missing ).as( "files named by a page that the program does not hold" ).isEmpty();
    }

    @Test
    @DisplayName( "a script or a style file loaded by a page carries the token of the build" )
    void loadedFilesCarryTheBuildToken() throws IOException
    {
        // Static files are served with a one-day cache. Without an address
        // that changes with the build, the browser shows the page of the new
        // version with the script — or the style — of the previous one for
        // up to a day. A number written by hand does the same job only as
        // long as nobody forgets to raise it.
        List< String > without = new ArrayList<>();
        int            scripts = 0;
        int            styles  = 0;
        for ( Path page : files( TEMPLATES, ".html" ) )
        {
            String text   = Files.readString( page, StandardCharsets.UTF_8 );
            var    script = SCRIPT_TAG.matcher( text );
            while ( script.find() )
            {
                var source = SOURCE.matcher( script.group( 1 ) );
                if ( !source.find() )
                {
                    continue;
                }
                scripts++;
                if ( !"?v={cacheBust}".equals( source.group( 2 ) ) )
                {
                    without.add( TEMPLATES.relativize( page ) + ": " + source.group( 1 ) );
                }
            }
            var style = STYLE_LINK.matcher( text );
            while ( style.find() )
            {
                styles++;
                if ( !"?v={cacheBust}".equals( style.group( 2 ) ) )
                {
                    without.add( TEMPLATES.relativize( page ) + ": " + style.group( 1 ) );
                }
            }
        }
        // Guard against a silently empty scan.
        assertThat( scripts ).as( "script files loaded by the pages" ).isGreaterThanOrEqualTo( 15 );
        assertThat( styles ).as( "style files loaded by the pages" ).isGreaterThanOrEqualTo( 15 );
        assertThat( without ).as( "files loaded without ?v={cacheBust}" ).isEmpty();
    }

    @Test
    @DisplayName( "the check sees a style sheet with a number written by hand, and one without anything" )
    void styleLinkDetectorRecognisesTheForms()
    {
        var byHand = STYLE_LINK.matcher( "<link rel=\"stylesheet\" href=\"/css/mobile.css?v=8\">" );
        assertThat( byHand.find() ).isTrue();
        assertThat( byHand.group( 1 ) ).isEqualTo( "/css/mobile.css" );
        assertThat( byHand.group( 2 ) ).isEqualTo( "?v=8" );

        var bare = STYLE_LINK.matcher( "<link rel=\"stylesheet\" href=\"/css/theme.css\">" );
        assertThat( bare.find() ).isTrue();
        assertThat( bare.group( 2 ) ).isNull();

        assertThat( STYLE_LINK.matcher( "<link rel=\"icon\" type=\"image/svg+xml\" href=\"/favicon.svg\">" ).find() )
                .as( "the icon is not a style sheet" ).isFalse();
    }

    @Test
    @DisplayName( "nobody defines the function a second time" )
    void noOtherCopy() throws IOException
    {
        List< String > copies = new ArrayList<>();
        List< Path >   others = new ArrayList<>( files( TEMPLATES, ".html" ) );
        files( SCRIPTS, ".js" ).stream().filter( p -> !p.equals( SHARED ) ).forEach( others::add );
        for ( Path file : others )
        {
            if ( OWN_COPY.matcher( Files.readString( file, StandardCharsets.UTF_8 ) ).find() )
            {
                copies.add( RESOURCES.relativize( file ).toString() );
            }
        }
        assertThat( copies ).as( "files with their own escapeHtml / highlightHtml" ).isEmpty();
    }

    // ---------------------------------------------------------------- fonts

    private static final Path    THEME          = STATIC.resolve( Path.of( "css", "theme.css" ) );
    /** A font family given to something: in a style sheet, in a style attribute. */
    private static final Pattern FONT_FAMILY    = Pattern.compile( "font-family\\s*:\\s*([^;}\"]*)" );
    /** The `font` shorthand, and a font set from a script: both name a family without saying so. */
    private static final Pattern FONT_OTHERWISE = Pattern.compile( "(?<![-\\w])font\\s*:|\\bfontFamily\\b|\\.font\\s*=" );
    /** Where one of the two families gets its list of fonts. */
    private static final Pattern FONT_LIST      = Pattern.compile( "--(?:font-ui|mono)\\s*:" );
    private static final List< String > FONTS_A_PAGE_MAY_NAME = List.of( "var(--font-ui)", "var(--mono)", "inherit" );

    @Test
    @DisplayName( "the two font families get their list of fonts once, in theme.css — and every page loads it" )
    void fontFamiliesAreDefinedOnce() throws IOException
    {
        String theme = Files.readString( THEME, StandardCharsets.UTF_8 );
        assertThat( theme ).containsOnlyOnce( "--font-ui:" ).containsOnlyOnce( "--mono:" );

        List< String > elsewhere = new ArrayList<>();
        List< Path >   others    = new ArrayList<>( files( TEMPLATES, ".html" ) );
        files( STATIC, ".css" ).stream().filter( f -> !f.equals( THEME ) ).forEach( others::add );
        files( SCRIPTS, ".js" ).forEach( others::add );
        for ( Path file : others )
        {
            if ( FONT_LIST.matcher( Files.readString( file, StandardCharsets.UTF_8 ) ).find() )
            {
                elsewhere.add( RESOURCES.relativize( file ).toString() );
            }
        }
        assertThat( elsewhere ).as( "files that give --font-ui or --mono a list of their own" ).isEmpty();

        for ( Path page : files( TEMPLATES, ".html" ) )
        {
            assertThat( Files.readString( page, StandardCharsets.UTF_8 ) )
                    .as( "%s loads the style sheet that defines the fonts", TEMPLATES.relativize( page ) )
                    .contains( "href=\"/css/theme.css?" );
        }
    }

    @Test
    @DisplayName( "a page, a style sheet or a script names a font family by its variable — never a list of fonts of its own" )
    void noFontListOfItsOwn() throws IOException
    {
        List< String > found = new ArrayList<>();
        List< Path >   all   = new ArrayList<>( files( TEMPLATES, ".html" ) );
        all.addAll( files( STATIC, ".css" ) );
        all.addAll( files( SCRIPTS, ".js" ) );
        for ( Path file : all )
        {
            // Comments speak of fonts in plain words ("the fixed-width font: …"): they are not read.
            String text = Files.readString( file, StandardCharsets.UTF_8 )
                               .replaceAll( "(?s)/\\*.*?\\*/", "" )
                               .replaceAll( "(?s)<!--.*?-->", "" );
            found.addAll( fontsOutsideTheFamilies( text, RESOURCES.relativize( file ).toString() ) );
        }
        assertThat( found ).as( "fonts named outside the two families" ).isEmpty();
    }

    @Test
    @DisplayName( "the check sees a list of fonts, a single font, the font shorthand and a font set from a script — and lets the variables through" )
    void fontCheckSeesWhatItShould()
    {
        assertThat( fontsOutsideTheFamilies( "body { font-family: var(--font-ui); } td { font-family:var(--mono) } select { font-family: inherit; }", "p" ) )
                .isEmpty();
        assertThat( fontsOutsideTheFamilies( "body { font-family: \"Segoe UI\", Roboto, sans-serif; }", "p" ) ).hasSize( 1 );
        assertThat( fontsOutsideTheFamilies( "<code style=\"font-family: monospace\">x</code>", "p" ) ).hasSize( 1 );
        assertThat( fontsOutsideTheFamilies( "button { font: 12px Arial; }", "p" ) ).hasSize( 1 );
        assertThat( fontsOutsideTheFamilies( "el.style.fontFamily = 'Arial'; ctx.font = '10px monospace';", "p" ) ).hasSize( 2 );
        assertThat( fontsOutsideTheFamilies( "th { font-size: 0.7rem; font-weight: 600; }", "p" ) ).as( "size and weight are not a family" ).isEmpty();
    }

    @Test
    @DisplayName( "buttons, fields and lists take the interface font by default — a rule that weighs nothing, so that a page may still ask for --mono" )
    void formControlsTakeTheInterfaceFont() throws IOException
    {
        String theme = Files.readString( THEME, StandardCharsets.UTF_8 ).replaceAll( "\\s+", " " );
        assertThat( theme ).contains( ":where( button, input, select, textarea ) { font-family: var(--font-ui); }" );
    }

    @Test
    @DisplayName( "what a page shows as code takes the fixed-width family of the program — not the browser's own, which is another font" )
    void codeTakesTheFixedWidthFamily() throws IOException
    {
        String theme = Files.readString( THEME, StandardCharsets.UTF_8 ).replaceAll( "\\s+", " " );
        assertThat( theme ).contains( ":where( code, pre, kbd, samp ) { font-family: var(--mono); }" );
    }

    private static List< String > fontsOutsideTheFamilies( String text, String where )
    {
        List< String > found = new ArrayList<>();
        var family = FONT_FAMILY.matcher( text );
        while ( family.find() )
        {
            String value = family.group( 1 ).trim();
            if ( !FONTS_A_PAGE_MAY_NAME.contains( value ) )
            {
                found.add( where + ": font-family: " + value );
            }
        }
        var otherwise = FONT_OTHERWISE.matcher( text );
        while ( otherwise.find() )
        {
            found.add( where + ": " + otherwise.group().trim() );
        }
        return found;
    }

    // ---------------------------------------------------------------- template expressions in comments

    private static final Pattern HTML_COMMENT = Pattern.compile( "<!--(.*?)-->", Pattern.DOTALL );
    private static final Pattern SCRIPT_BODY  = Pattern.compile( "<script\\b[^>]*>(.*?)</script>", Pattern.DOTALL );
    private static final Pattern JS_COMMENT   = Pattern.compile( "(?<![:'\"])//[^\\n]*|/\\*.*?\\*/", Pattern.DOTALL );

    /** What the template engine takes for an expression: a brace directly followed by a name. */
    private static final Pattern EXPRESSION = Pattern.compile( "\\{[A-Za-z_][A-Za-z0-9_.]*\\}" );

    @Test
    @DisplayName( "no template expression sits in a comment: the engine renders it there too" )
    void noTemplateExpressionInAComment() throws IOException
    {
        // The engine knows nothing of HTML or JavaScript comments. An
        // expression left in one is rendered like any other: the page then
        // carries the data twice, once in a place where nobody escaped it
        // for (/states used to write its whole topology into a comment).
        List< String > found = new ArrayList<>();
        for ( Path page : files( TEMPLATES, ".html" ) )
        {
            String text = Files.readString( page, StandardCharsets.UTF_8 );
            found.addAll( expressionsIn( HTML_COMMENT, text, 1, TEMPLATES.relativize( page ) + ": HTML comment" ) );
            var script = SCRIPT_BODY.matcher( text );
            while ( script.find() )
            {
                found.addAll( expressionsIn( JS_COMMENT, script.group( 1 ), 0, TEMPLATES.relativize( page ) + ": script comment" ) );
            }
        }
        assertThat( found ).as( "template expressions found in comments" ).isEmpty();
    }

    @Test
    @DisplayName( "the detector sees an expression in an HTML comment and in a script comment, not a brace followed by a space" )
    void commentDetectorRecognisesTheForms()
    {
        assertThat( expressionsIn( HTML_COMMENT, "<!-- the {topologyJson.raw} value -->", 1, "x" ) ).hasSize( 1 );
        assertThat( expressionsIn( HTML_COMMENT, "<!-- the { topologyJson } value, an object {} -->", 1, "x" ) ).isEmpty();
        assertThat( expressionsIn( JS_COMMENT, "var a = 1; // uses {cacheBust}\nvar b = 2;", 0, "x" ) ).hasSize( 1 );
        assertThat( expressionsIn( JS_COMMENT, "/* {name} */ var u = 'http://x/{id}';", 0, "x" ) )
                .as( "the // of an address is not a comment" ).hasSize( 1 );
        assertThat( expressionsIn( JS_COMMENT, "window.TOPOLOGY = {topologyJson.raw};", 0, "x" ) )
                .as( "an expression in code is what templates are for" ).isEmpty();
    }

    private static List< String > expressionsIn( Pattern comment, String text, int group, String where )
    {
        List< String > found = new ArrayList<>();
        var            match = comment.matcher( text );
        while ( match.find() )
        {
            var expression = EXPRESSION.matcher( match.group( group ) );
            while ( expression.find() )
            {
                found.add( where + " holds " + expression.group() );
            }
        }
        return found;
    }

    /** The text of a static file named by its address ({@code /js/users.js}); empty when there is no such file. */
    private static String textOf( String address )
    {
        Path file = STATIC.resolve( address.substring( 1 ) );
        try
        {
            return Files.isRegularFile( file ) ? Files.readString( file, StandardCharsets.UTF_8 ) : "";
        }
        catch ( IOException e )
        {
            throw new UncheckedIOException( e );
        }
    }

    private static List< Path > files( Path root, String extension ) throws IOException
    {
        try ( Stream< Path > walk = Files.walk( root ) )
        {
            return walk.filter( Files::isRegularFile ).filter( p -> p.toString().endsWith( extension ) ).toList();
        }
    }
}
