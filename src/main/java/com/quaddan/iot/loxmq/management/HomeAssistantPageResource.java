/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.management;

import com.quaddan.iot.loxmq.config.LoxoneConfig;
import io.quarkus.qute.CheckedTemplate;
import io.quarkus.qute.TemplateInstance;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;

@Path( "/home-assistant" )
@Produces( MediaType.TEXT_HTML )
@Tag( name = "Home Assistant page", description = "Configure MQTT discovery for Home Assistant." )
public class HomeAssistantPageResource
{
    @Inject
    LoxoneConfig config;

    @CheckedTemplate
    static class Templates
    {
        public static native TemplateInstance homeAssistant();
    }

    @GET
    public TemplateInstance get()
    {
        if ( !config.management().homeAssistantPageVisible() ) { throw new NotFoundException(); }
        return Templates.homeAssistant();
    }
}
