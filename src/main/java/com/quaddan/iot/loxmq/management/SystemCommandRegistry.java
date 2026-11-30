package com.quaddan.iot.loxmq.management;

import com.quaddan.iot.loxmq.miniserver.http.UrlPath;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.InputStream;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Server-side allow-list for {@code POST /api/v1/system-command}, derived at
 * startup from the very same catalogue the {@code /system} page renders:
 * {@code META-INF/resources/js/system-commands.json}. The registry file is the
 * single source of truth — a command is runnable iff it appears there, so
 * adding an entry to the JSON both lists it in the UI and authorises it on the
 * backend, and nothing outside the curated set (notably user-management, token
 * and crypto commands) can ever be routed through this diagnostic surface.
 * <p>
 * Parsed with {@link ObjectMapper#readTree} into a {@link JsonNode} tree (no
 * reflective binding to a DTO) so it stays native-image safe; the JSON file is
 * declared under {@code quarkus.native.resources.includes} so the classloader
 * can still read it from the native binary.
 * <p>
 * Fail-closed: if the catalogue cannot be read or is empty, every command is
 * rejected rather than silently widening access.
 */
@ApplicationScoped
public class SystemCommandRegistry
{
    private static final Logger LOG = Logger.getLogger( SystemCommandRegistry.class );

    private static final String RESOURCE = "META-INF/resources/js/system-commands.json";

    @Inject
    ObjectMapper jsonMapper;

    /** Commands allowed verbatim (no trailing argument). */
    private Set<String> exact = Collections.emptySet();

    /** Commands carrying a {@code param} — allowed as {@code <cmd>/<value>}. */
    private Set<String> paramPrefixes = Collections.emptySet();

    /** For a parameterised command, the form its value must have (from the
     *  catalogue's {@code param.pattern}); no entry = no particular form. */
    private Map<String, Pattern> valueForms = Collections.emptyMap();

    @PostConstruct
    void load()
    {
        Set<String>          exactSet = new LinkedHashSet<>();
        Set<String>          paramSet = new LinkedHashSet<>();
        Map<String, Pattern> forms    = new LinkedHashMap<>();
        try ( InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream( RESOURCE ) )
        {
            if ( in == null )
            {
                LOG.errorf( "System-command catalogue not found on classpath (%s) — all system commands will be rejected", RESOURCE );
                return;
            }
            JsonNode root = jsonMapper.readTree( in );
            for ( JsonNode domain : root.path( "domains" ) )
            {
                for ( JsonNode command : domain.path( "commands" ) )
                {
                    String cmd = command.path( "cmd" ).asText( "" ).trim();
                    if ( cmd.isEmpty() )
                    {
                        continue;
                    }
                    if ( command.has( "param" ) )
                    {
                        paramSet.add( cmd );
                        String form = command.path( "param" ).path( "pattern" ).asText( "" );
                        if ( !form.isEmpty() )
                        {
                            // A pattern that does not compile ends in the catch
                            // below: the whole catalogue is refused, not this
                            // one check skipped.
                            forms.put( cmd, Pattern.compile( form ) );
                        }
                    }
                    else
                    {
                        exactSet.add( cmd );
                    }
                }
            }
        }
        catch ( Exception e )
        {
            LOG.errorf( e, "Failed to load system-command catalogue (%s) — all system commands will be rejected", RESOURCE );
            return;
        }
        this.exact = Collections.unmodifiableSet( exactSet );
        this.paramPrefixes = Collections.unmodifiableSet( paramSet );
        this.valueForms    = Collections.unmodifiableMap( forms );
        LOG.infof( "System-command catalogue loaded: %d fixed + %d parameterised commands allowed",
                   exact.size(), paramPrefixes.size() );
    }

    /**
     * @return {@code true} iff {@code cmd} is an exact catalogue entry, or the
     *         {@code <cmd>/<value>} form of a parameterised one.
     */
    public boolean isAllowed( String cmd )
    {
        return resolve( cmd ).isPresent();
    }

    /**
     * The path to request on the Miniserver for {@code cmd}, or empty when
     * the command may not run.
     *
     * <p>A fixed command is returned as it is. For a parameterised command
     * {@code <cmd>/<value>}, the value must be <b>one</b> path segment — it
     * may not hold what would turn it into another address ({@code /},
     * {@code ?}, {@code #}, {@code %}, {@code &}, a backslash, a control
     * character, {@code .} or {@code ..}) — and must have the form the
     * catalogue gives for it, if any. The value is then percent-encoded for
     * the URL (a space becomes {@code %20}). Without these checks
     * {@code <cmd>/x/../../<any other command>} would pass the list.
     */
    public Optional<String> resolve( String cmd )
    {
        if ( cmd == null || cmd.isBlank() )
        {
            return Optional.empty();
        }
        if ( exact.contains( cmd ) )
        {
            return Optional.of( cmd );
        }
        for ( String command : paramPrefixes )
        {
            String prefix = command + "/";
            if ( !cmd.startsWith( prefix ) )
            {
                continue;
            }
            String  value = cmd.substring( prefix.length() );
            Pattern form  = valueForms.get( command );
            if ( !isOneSegment( value ) || ( form != null && !form.matcher( value ).matches() ) )
            {
                return Optional.empty();
            }
            try
            {
                return Optional.of( prefix + UrlPath.segment( value ) );
            }
            catch ( IllegalArgumentException notUsable )
            {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }

    private static boolean isOneSegment( String value )
    {
        if ( value.isBlank() || value.equals( "." ) || value.equals( ".." ) )
        {
            return false;
        }
        for ( int i = 0; i < value.length(); i++ )
        {
            char c = value.charAt( i );
            if ( c == '/' || c == '\\' || c == '?' || c == '#' || c == '%' || c == '&' || Character.isISOControl( c ) )
            {
                return false;
            }
        }
        return true;
    }
}
