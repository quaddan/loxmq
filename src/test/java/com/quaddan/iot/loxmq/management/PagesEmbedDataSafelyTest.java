/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.CommandSurface;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.ControlInfo;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.StateRef;
import com.quaddan.iot.loxmq.miniserver.session.LoxApp3MetadataResolver.Topology;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * The three pages that write names of the structure file into their script
 * ({@code /states}, {@code /commands}, {@code /schedules}), rendered with
 * names chosen to break out of it.
 */
@QuarkusTest
@DisplayName( "Pages — a name of the structure file cannot end the script it is written into" )
class PagesEmbedDataSafelyTest
{
    private static final String UUID = "0a5fa72f-018b-0050-1900000000000000";

    /** Ends a script element, then an HTML comment — whichever the name is written into. */
    private static final String BREAK_OUT = "</script><img src=x onerror=alert(1)>-->";

    private static final String ROOM     = "ROOM-MARKER" + BREAK_OUT;
    private static final String CATEGORY = "CATEGORY-MARKER" + BREAK_OUT;
    private static final String CONTROL  = "CONTROL-MARKER" + BREAK_OUT;
    private static final String STATE    = "STATE-MARKER" + BREAK_OUT;
    private static final String MODE     = "MODE-MARKER" + BREAK_OUT;

    @InjectMock
    LoxApp3MetadataResolver resolver;

    @BeforeEach
    void structureFileWithHostileNames()
    {
        Topology topology = new Topology( List.of( ROOM ), List.of( CATEGORY ),
                                          List.of( new ControlInfo( CONTROL, ROOM, CATEGORY, "Switch", UUID ) ) );
        when( resolver.topology() ).thenReturn( topology );
        when( resolver.commandSurface() ).thenReturn(
                new CommandSurface( topology, Map.of( UUID, List.of( new StateRef( STATE, UUID ) ) ) ) );
        when( resolver.operatingModes() ).thenReturn( Map.of( 7, MODE ) );
    }

    @Test
    @DisplayName( "/states: the names are there as data, never as markup — and the topology is written once" )
    void statesPage()
    {
        String page = page( "/states" );

        assertNoMarkupFromTheNames( page );
        assertThat( page ).contains( "ROOM-MARKER\\u003c/script>", "CONTROL-MARKER\\u003c/script>" );
        // The room is named twice in one topology (the list of rooms, the control):
        // more than that means the page wrote the topology a second time.
        assertThat( occurrences( page, "ROOM-MARKER" ) ).isEqualTo( 2 );
        assertThat( occurrences( page, "CONTROL-MARKER" ) ).isEqualTo( 1 );
    }

    @Test
    @DisplayName( "/commands: the names of rooms, controls and states are there as data, never as markup" )
    void commandsPage()
    {
        String page = page( "/commands" );

        assertNoMarkupFromTheNames( page );
        assertThat( page ).contains( "CONTROL-MARKER\\u003c/script>", "STATE-MARKER\\u003c/script>" );
        assertThat( occurrences( page, "CONTROL-MARKER" ) ).isEqualTo( 1 );
        assertThat( occurrences( page, "STATE-MARKER" ) ).isEqualTo( 1 );
    }

    @Test
    @DisplayName( "/schedules: the name of an operating mode is there as data, never as markup" )
    void schedulesPage()
    {
        String page = page( "/schedules" );

        assertNoMarkupFromTheNames( page );
        assertThat( page ).contains( "MODE-MARKER\\u003c/script>" );
        assertThat( occurrences( page, "MODE-MARKER" ) ).isEqualTo( 1 );
    }

    // ---------------------------------------------------------------- helpers

    private static String page( String path )
    {
        return given().when().get( path ).then().statusCode( 200 ).extract().asString();
    }

    private static void assertNoMarkupFromTheNames( String page )
    {
        assertThat( page ).doesNotContain( "<img src=x" );
        assertThat( page ).doesNotContain( "MARKER</script>" );
    }

    private static int occurrences( String text, String word )
    {
        int count = 0;
        for ( int at = text.indexOf( word ); at >= 0; at = text.indexOf( word, at + word.length() ) )
        {
            count++;
        }
        return count;
    }
}
