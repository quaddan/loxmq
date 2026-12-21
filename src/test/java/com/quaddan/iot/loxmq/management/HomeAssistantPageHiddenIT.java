/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusIntegrationTest;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

@QuarkusIntegrationTest
@QuarkusTestResource( value = HomeAssistantPageHiddenIT.HiddenPage.class, restrictToAnnotatedClass = true )
class HomeAssistantPageHiddenIT
{
    public static class HiddenPage extends HomeAssistantDiscoveryIT.TestData
    {
        @Override
        public Map< String, String > start()
        {
            var config = new HashMap<>( super.start() );
            config.put( "loxone.management.home-assistant-page-visible", "false" );
            return config;
        }
    }

    @Test
    void hiddenPageAndNavigationAreIndependentOfDiscovery()
    {
        for ( String page : List.of( "/", "/states", "/commands", "/schedules", "/users", "/logs", "/system" ) )
        {
            given().get( page ).then().statusCode( 200 ).body( not( containsString( "href=\"/home-assistant\"" ) ) );
        }
        given().get( "/home-assistant" ).then().statusCode( 404 );
        String api = "/api/v1/home-assistant";
        long revision = given().get( api ).then().statusCode( 200 ).extract().jsonPath().getLong( "revision" );
        given().contentType( "application/json" ).body( Map.of( "revision", revision, "enabled", true, "selection", Map.of() ) )
                .put( api ).then().statusCode( 200 ).body( "enabled", equalTo( true ) );
        given().get( "/home-assistant" ).then().statusCode( 404 );
    }
}
