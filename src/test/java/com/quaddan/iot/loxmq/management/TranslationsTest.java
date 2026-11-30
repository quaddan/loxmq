/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The translations of the web interface ({@code js/i18n.js}) hold together.
 *
 * <p>A key that is missing in one language, or that a page names without it
 * being defined, does not break anything a test would see: the page simply
 * shows English, or the raw key, in the middle of a French or German screen.
 * This test reads the dictionary and the pages so that it is seen here.
 * Pure POJO test.
 */
@DisplayName( "Translations — the three languages hold the same keys, every key a page names exists" )
class TranslationsTest
{
    private static final Path RESOURCES = Path.of( System.getProperty( "basedir", "" ), "src", "main", "resources" );
    private static final Path I18N      = RESOURCES.resolve( Path.of( "META-INF", "resources", "js", "i18n.js" ) );

    private static final List< String > LANGUAGES = List.of( "fr", "en", "de" );

    /** The line that opens the dictionary of one language. */
    private static final Pattern LANGUAGE_START = Pattern.compile( "^\\s{8}(fr|en|de)\\s*:\\s*\\{\\s*$" );
    private static final Pattern LANGUAGE_END   = Pattern.compile( "^\\s{8}\\},?\\s*$" );

    /**
     * {@code 'some.key': 'text'} — one entry. A line may hold several of
     * them (the months, the weekdays), and a text may hold an escaped
     * apostrophe ({@code 'l\'heure'}).
     */
    private static final Pattern ENTRY = Pattern.compile( "'([A-Za-z0-9_.\\-]+)'\\s*:\\s*'((?:[^'\\\\]|\\\\.)*)'" );

    private static final Pattern PLACEHOLDER = Pattern.compile( "\\{(\\w+)\\}" );

    /** language → key → text, in the order of the file. */
    private static final Map< String, Map< String, String > > DICTIONARY = new LinkedHashMap<>();

    /** language → keys defined more than once. */
    private static final Map< String, List< String > > DEFINED_TWICE = new LinkedHashMap<>();

    @BeforeAll
    static void readDictionary() throws IOException
    {
        String language = null;
        for ( String line : Files.readAllLines( I18N, StandardCharsets.UTF_8 ) )
        {
            Matcher start = LANGUAGE_START.matcher( line );
            if ( start.matches() )
            {
                language = start.group( 1 );
                DICTIONARY.put( language, new LinkedHashMap<>() );
                DEFINED_TWICE.put( language, new ArrayList<>() );
                continue;
            }
            if ( language == null )
            {
                continue;
            }
            if ( LANGUAGE_END.matcher( line ).matches() )
            {
                language = null;
                continue;
            }
            for ( String[] entry : entriesIn( line ) )
            {
                if ( DICTIONARY.get( language ).put( entry[ 0 ], entry[ 1 ] ) != null )
                {
                    DEFINED_TWICE.get( language ).add( entry[ 0 ] );
                }
            }
        }
    }

    /** The entries of one line of the dictionary, as {@code { key, text }} — none for a comment line. */
    private static List< String[] > entriesIn( String line )
    {
        List< String[] > entries = new ArrayList<>();
        if ( line.strip().startsWith( "//" ) )
        {
            return entries;
        }
        Matcher entry = ENTRY.matcher( line );
        while ( entry.find() )
        {
            entries.add( new String[]{ entry.group( 1 ), entry.group( 2 ) } );
        }
        return entries;
    }

    @Test
    @DisplayName( "the dictionary was read: three languages, several hundred keys each" )
    void dictionaryWasRead()
    {
        // Guard against a silently empty scan (file moved, layout changed).
        assertThat( DICTIONARY.keySet() ).containsExactlyInAnyOrderElementsOf( LANGUAGES );
        assertThat( DICTIONARY.get( "en" ).size() ).isGreaterThanOrEqualTo( 300 );
        assertThat( DICTIONARY.get( "en" ) ).containsKeys( "nav.states", "common.cancel", "users.tab.view" );
        // Entries that share their line with another one (two months, two weekdays per line).
        assertThat( DICTIONARY.get( "en" ) ).containsEntry( "schedules.month.1", "Jan" )
                                            .containsEntry( "schedules.month.2", "Feb" )
                                            .containsEntry( "schedules.weekday.5", "Sat" );
        assertThat( DICTIONARY.get( "de" ) ).containsKeys( "schedules.month.12", "schedules.occurrence.5" );
    }

    @Test
    @DisplayName( "the reader sees every entry of a line, an apostrophe inside a text, and no entry in a comment" )
    void readerSeesEveryEntryOfALine()
    {
        assertThat( entriesIn( "            'schedules.month.1':  'Jan',  'schedules.month.2':  'Feb'," ) )
                .extracting( entry -> entry[ 0 ] + "=" + entry[ 1 ] )
                .containsExactly( "schedules.month.1=Jan", "schedules.month.2=Feb" );
        assertThat( entriesIn( "            'users.auth.accessCode':     'code d\\'accès : {n}'," ) )
                .extracting( entry -> entry[ 0 ] + "=" + entry[ 1 ] )
                .containsExactly( "users.auth.accessCode=code d\\'accès : {n}" );
        assertThat( entriesIn( "            // ---- 'not.a.key': 'in a comment' ----" ) ).isEmpty();
        assertThat( entriesIn( "        fr: {" ) ).isEmpty();
    }

    @Test
    @DisplayName( "every text of the dictionary is used: a page, or a script, names its key — or a prefix that reaches it" )
    void everyKeyIsUsed() throws IOException
    {
        // A text that nothing shows is dead weight in three languages, and it
        // hides the texts that are missing: 94 such keys had piled up (a page
        // re-done, a label renamed) before they were removed.
        Set< String > named    = new TreeSet<>();
        Set< String > prefixes = new TreeSet<>();
        for ( Path file : pagesAndScripts() )
        {
            String text = Files.readString( file, StandardCharsets.UTF_8 );
            named.addAll( keysNamedIn( text ) );
            Matcher quoted = QUOTED_KEY.matcher( text );
            while ( quoted.find() )
            {
                ( quoted.group( 1 ).endsWith( "." ) ? prefixes : named ).add( quoted.group( 1 ) );
            }
        }

        List< String > unused = new ArrayList<>();
        for ( String key : DICTIONARY.get( "en" ).keySet() )
        {
            if ( !named.contains( key ) && prefixes.stream().noneMatch( key::startsWith ) )
            {
                unused.add( key );
            }
        }

        assertThat( named.size() ).as( "keys found in the pages (guard against an empty scan)" ).isGreaterThanOrEqualTo( 300 );
        assertThat( unused )
                .as( "texts of i18n.js that no page or script names — use them, or remove them from the three languages" )
                .isEmpty();
    }

    @Test
    @DisplayName( "French, English and German hold exactly the same keys" )
    void sameKeysInEveryLanguage()
    {
        Set< String > english = DICTIONARY.get( "en" ).keySet();
        for ( String language : LANGUAGES )
        {
            Set< String > keys    = DICTIONARY.get( language ).keySet();
            Set< String > missing = new TreeSet<>( english );
            missing.removeAll( keys );
            Set< String > extra = new TreeSet<>( keys );
            extra.removeAll( english );
            assertThat( missing ).as( "keys of the English dictionary missing in '%s'", language ).isEmpty();
            assertThat( extra ).as( "keys of '%s' that English does not have", language ).isEmpty();
        }
    }

    @Test
    @DisplayName( "no key is defined twice in a language (the second definition would silently win)" )
    void noKeyDefinedTwice()
    {
        assertThat( DEFINED_TWICE ).allSatisfy(
                ( language, keys ) -> assertThat( keys ).as( "keys defined twice in '%s'", language ).isEmpty() );
    }

    @Test
    @DisplayName( "a text has the same {placeholders} in the three languages" )
    void samePlaceholdersInEveryLanguage()
    {
        List< String > different = new ArrayList<>();
        for ( String key : DICTIONARY.get( "en" ).keySet() )
        {
            Set< String > english = placeholders( DICTIONARY.get( "en" ).get( key ) );
            for ( String language : LANGUAGES )
            {
                String text = DICTIONARY.get( language ).get( key );
                if ( text != null && !placeholders( text ).equals( english ) )
                {
                    different.add( key + " (" + language + ": " + placeholders( text ) + ", en: " + english + ")" );
                }
            }
        }
        assertThat( different ).as( "texts whose placeholders differ from the English ones" ).isEmpty();
    }

    @Test
    @DisplayName( "every key named by a page or a script is defined" )
    void everyKeyNamedByAPageIsDefined() throws IOException
    {
        Set< String >  defined = DICTIONARY.get( "en" ).keySet();
        List< String > unknown = new ArrayList<>();
        int            named   = 0;

        for ( Path file : pagesAndScripts() )
        {
            String text = Files.readString( file, StandardCharsets.UTF_8 );
            for ( String key : keysNamedIn( text ) )
            {
                named++;
                boolean known = key.endsWith( "." )
                                ? defined.stream().anyMatch( k -> k.startsWith( key ) )     // 'prefix.' + variable
                                : defined.contains( key );
                if ( !known )
                {
                    unknown.add( RESOURCES.relativize( file ) + ": " + key );
                }
            }
        }

        assertThat( named ).as( "keys found in the pages (guard against an empty scan)" ).isGreaterThanOrEqualTo( 300 );
        assertThat( unknown ).as( "keys named by a page but not defined in i18n.js" ).isEmpty();
    }

    @Test
    @DisplayName( "a key kept in a table or passed as an argument is defined too: every text shaped like a key is one" )
    void everyTextShapedLikeAKeyIsDefined() throws IOException
    {
        // Keys are not always written inside t( … ): the field table of the
        // Users page holds them (labelKey: 'users.field.name'), a function may
        // receive one. Such a key that does not exist would be shown as it
        // is. So: a quoted text that starts with a namespace of the
        // dictionary ("users.", "logs."…) must be a key, or a prefix of keys.
        Set< String > defined    = DICTIONARY.get( "en" ).keySet();
        Set< String > namespaces = new TreeSet<>();
        defined.forEach( key -> namespaces.add( key.substring( 0, key.indexOf( '.' ) ) ) );

        List< String > unknown = new ArrayList<>();
        int            found   = 0;
        for ( Path file : pagesAndScripts() )
        {
            for ( String text : keyShapedTextsIn( Files.readString( file, StandardCharsets.UTF_8 ), namespaces ) )
            {
                found++;
                boolean known = text.endsWith( "." ) ? defined.stream().anyMatch( k -> k.startsWith( text ) ) : defined.contains( text );
                if ( !known )
                {
                    unknown.add( RESOURCES.relativize( file ) + ": " + text );
                }
            }
        }

        assertThat( found ).as( "texts shaped like a key (guard against an empty scan)" ).isGreaterThanOrEqualTo( 200 );
        assertThat( unknown ).as( "texts shaped like a translation key that are not defined in i18n.js" ).isEmpty();
    }

    @Test
    @DisplayName( "the key-shape detector: a key in a table is seen, a file name and a text of another kind are not" )
    void keyShapeDetectorFindsTheForms()
    {
        Set< String > namespaces = Set.of( "users", "logs", "commands" );

        assertThat( keyShapedTextsIn( "{ key: 'name', labelKey: 'users.field.name', type: 'text' }", namespaces ) )
                .containsExactly( "users.field.name" );
        assertThat( keyShapedTextsIn( "submitAuthOp('password', 'auth-pw', 'users.auth.password');", namespaces ) )
                .containsExactly( "users.auth.password" );
        assertThat( keyShapedTextsIn( "x = t('users.stateLabel.' + i);", namespaces ) ).containsExactly( "users.stateLabel." );
        assertThat( keyShapedTextsIn( "open('commands.log'); load('logs.json'); q('td.validity-cell'); s = 'users';", namespaces ) )
                .as( "a file name, a selector, a single word" ).isEmpty();
    }

    @Test
    @DisplayName( "the detector finds the keys of an attribute, of t('…'), of a choice between two keys and of a key built from a prefix" )
    void detectorFindsTheForms()
    {
        assertThat( keysNamedIn( "<span data-i18n=\"nav.states\">States</span>" ) ).containsExactly( "nav.states" );
        assertThat( keysNamedIn( "<html data-i18n-page-title=\"logs.pageTitle\">" ) ).containsExactly( "logs.pageTitle" );
        assertThat( keysNamedIn( "<input data-i18n-attr=\"placeholder:a.b, title:c.d\">" ) ).containsExactly( "a.b", "c.d" );
        assertThat( keysNamedIn( "x = t('common.cancel');" ) ).containsExactly( "common.cancel" );
        assertThat( keysNamedIn( "x = t('users.toast.done', { name: n });" ) ).containsExactly( "users.toast.done" );
        assertThat( keysNamedIn( "b.textContent = t(showOld ? 'logs.btn.hideOld' : 'logs.btn.showOld');" ) )
                .containsExactly( "logs.btn.hideOld", "logs.btn.showOld" );
        assertThat( keysNamedIn( "x = t('schedules.month.' + m);" ) ).containsExactly( "schedules.month." );
        assertThat( keysNamedIn( "cell = '<td data-i18n=\"' + kindKey + '\">';" ) )
                .as( "an attribute a script fills in is not a key" ).isEmpty();
        assertThat( keysNamedIn( "x = t(key);  y = format('a.b');  // t('in.a.comment') is still text" ) )
                .as( "only what is inside a t( … ) call counts" ).containsExactly( "in.a.comment" );
    }

    // ---------------------------------------------------------------- helpers

    private static Set< String > placeholders( String text )
    {
        Set< String > found = new TreeSet<>();
        Matcher       m     = PLACEHOLDER.matcher( text );
        while ( m.find() )
        {
            found.add( m.group( 1 ) );
        }
        return found;
    }

    /** A key written out in an attribute — not one a script builds ({@code data-i18n="' + key + '"}). */
    private static final Pattern ATTRIBUTE_KEY  = Pattern.compile( "data-i18n(?:-html|-page-title)?=\"([A-Za-z0-9_.\\-]+)\"" );
    private static final Pattern ATTRIBUTE_LIST = Pattern.compile( "data-i18n-attr=\"([^\"]+)\"" );
    private static final Pattern T_CALL         = Pattern.compile( "(?<![A-Za-z0-9_$.])t\\(" );
    private static final Pattern LITERAL        = Pattern.compile( "'([A-Za-z0-9_.\\-]+)'" );

    /** The translation keys a page or a script names. A key that ends with a dot is a prefix completed at run time. */
    private static List< String > keysNamedIn( String text )
    {
        List< String > keys = new ArrayList<>();
        Matcher        attribute = ATTRIBUTE_KEY.matcher( text );
        while ( attribute.find() )
        {
            keys.add( attribute.group( 1 ) );
        }
        Matcher list = ATTRIBUTE_LIST.matcher( text );
        while ( list.find() )
        {
            for ( String pair : list.group( 1 ).split( "," ) )
            {
                int colon = pair.indexOf( ':' );
                if ( colon >= 0 )
                {
                    keys.add( pair.substring( colon + 1 ).strip() );
                }
            }
        }
        Matcher call = T_CALL.matcher( text );
        while ( call.find() )
        {
            // The first argument of t( … ): up to the first comma or the closing parenthesis at its level.
            String  argument = firstArgument( text, call.end() );
            Matcher literal  = LITERAL.matcher( argument );
            while ( literal.find() )
            {
                if ( literal.group( 1 ).contains( "." ) )
                {
                    keys.add( literal.group( 1 ) );
                }
            }
        }
        return keys;
    }

    /** A key between quotes of any kind, or a prefix of keys ({@code 'schedules.month.'}) completed at run time. */
    private static final Pattern QUOTED_KEY = Pattern.compile( "['\"`]([a-z]+(?:\\.[A-Za-z0-9_\\-]+)+\\.?)['\"`]" );

    private static final Pattern KEY_SHAPED = Pattern.compile( "'([a-z]+(?:\\.[A-Za-z0-9_]+)+\\.?)'" );
    private static final Pattern FILE_NAME  = Pattern.compile( ".*\\.(?:log|json|js|css|html|txt|svg|png)" );

    /** The quoted texts that start with one of {@code namespaces} and have the shape of a key. */
    private static List< String > keyShapedTextsIn( String text, Set< String > namespaces )
    {
        List< String > found   = new ArrayList<>();
        Matcher        literal = KEY_SHAPED.matcher( text );
        while ( literal.find() )
        {
            String candidate = literal.group( 1 );
            if ( namespaces.contains( candidate.substring( 0, candidate.indexOf( '.' ) ) )
                 && !FILE_NAME.matcher( candidate ).matches() )
            {
                found.add( candidate );
            }
        }
        return found;
    }

    private static String firstArgument( String text, int from )
    {
        int depth = 0;
        for ( int i = from; i < text.length(); i++ )
        {
            char c = text.charAt( i );
            if ( c == '(' || c == '{' || c == '[' )
            {
                depth++;
            }
            else if ( c == ')' || c == '}' || c == ']' )
            {
                if ( depth == 0 )
                {
                    return text.substring( from, i );
                }
                depth--;
            }
            else if ( c == ',' && depth == 0 )
            {
                return text.substring( from, i );
            }
        }
        return text.substring( from );
    }

    private static List< Path > pagesAndScripts() throws IOException
    {
        List< Path > files = new ArrayList<>();
        for ( Path root : List.of( RESOURCES.resolve( "templates" ), RESOURCES.resolve( Path.of( "META-INF", "resources", "js" ) ) ) )
        {
            try ( Stream< Path > walk = Files.walk( root ) )
            {
                walk.filter( Files::isRegularFile )
                    .filter( p -> p.toString().endsWith( ".html" ) || p.toString().endsWith( ".js" ) )
                    .filter( p -> !p.equals( I18N ) )
                    .forEach( files::add );
            }
        }
        return files;
    }
}
