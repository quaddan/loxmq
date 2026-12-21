/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package com.quaddan.iot.loxmq.discovery;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIOException;

class DiscoveryStoreTest
{
    @TempDir Path directory;

    @Test
    void selectionAndPendingWithdrawalSurviveRestart() throws IOException
    {
        DiscoveryStore store = new DiscoveryStore( directory, "site", "prod", new ObjectMapper() );
        assertThat( store.load() ).isEqualTo( DiscoveryStore.State.empty() );
        var saved = new DiscoveryStore.State( 17, true, Map.of( "contact", true ), "iot/homeassistant", Map.of( "contact", "iot/homeassistant" + HomeAssistantDiscoveryPayload.topicSuffix( "site", "contact" ) ) );
        store.save( saved );
        assertThat( new DiscoveryStore( directory, "site", "prod", new ObjectMapper() ).load() ).isEqualTo( saved );
        assertThat( new DiscoveryStore( directory, "other", "prod", new ObjectMapper() ).load() ).isEqualTo( DiscoveryStore.State.empty() );
    }

    @Test
    void previousWindowMonitorHistoryRemainsAvailableForWithdrawals() throws IOException
    {
        var store = new DiscoveryStore( directory, "site", "prod", new ObjectMapper() );
        var topic = "homeassistant" + HomeAssistantDiscoveryPayload.topicSuffix( "site", "monitor" );
        var saved = new DiscoveryStore.State( 1, true, Map.of( "monitor", false ), null, Map.of( "monitor", topic ),
                Map.of( "monitor", java.util.Set.of( "opening_old" ) ) );
        store.save( saved );
        Path path = directory.resolve( "site/home-assistant.json" );
        Files.writeString( path, Files.readString( path ).replace( "componentHistory", "windowComponents" ) );
        assertThat( store.load() ).isEqualTo( saved );
    }

    @Test
    void invalidFileIsReported() throws IOException
    {
        Path site = Files.createDirectories( directory.resolve( "site" ) );
        Files.writeString( site.resolve( "home-assistant.json" ), "{}" );
        var store = new DiscoveryStore( directory, "site", "prod", new ObjectMapper() );
        assertThatIOException().isThrownBy( store::load );
    }

    // What the file system throws often carries nothing but a path: an operator who upgraded
    // without the new service file was shown "/opt/loxmq/data" and nothing else.
    @Test
    void folderThatCannotBeWrittenIsNamedWithTheReason() throws IOException
    {
        // A file where the folder of the installation should be: nothing can be created under it.
        Path folder = directory.resolve( "site" );
        Files.writeString( folder, "in the way" );
        var store = new DiscoveryStore( directory, "site", "prod", new ObjectMapper() );
        assertThatIOException().isThrownBy( () -> store.save( DiscoveryStore.State.empty() ) )
                               .isInstanceOf( DiscoveryStore.StorageException.class )
                               .withMessageStartingWith( "The Home Assistant data cannot be written to " + folder.toAbsolutePath() + " (" )
                               .withMessageContaining( "LOXMQ_DATA_DIR" )
                               .withMessageNotContaining( "()" );
        assertThat( Files.readString( folder ) ).as( "what was in the way is left alone" ).isEqualTo( "in the way" );
    }

    @Test
    void fileThatCannotBeReadIsNamedWithTheReason() throws IOException
    {
        // A folder where the data file should be: it cannot be read as a file.
        Path file = Files.createDirectories( directory.resolve( "site" ).resolve( "home-assistant.json" ) );
        var store = new DiscoveryStore( directory, "site", "prod", new ObjectMapper() );
        assertThatIOException().isThrownBy( store::load )
                               .isInstanceOf( DiscoveryStore.StorageException.class )
                               .withMessageStartingWith( "The Home Assistant data cannot be read from " + file.toAbsolutePath() + " (" )
                               .withMessageNotContaining( "()" );
    }
}
