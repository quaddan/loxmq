/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.discovery;

import java.util.List;
import java.util.Map;

/** Fixed, group-wide actions documented for Central Objects in the Structure File. */
record CentralButton(String command, String name)
{
    private static final CentralButton STOP = new CentralButton( "stop", "Stop" );
    private static final Map< String, List< CentralButton > > BY_TYPE = Map.of(
            "CentralGate", List.of( new CentralButton( "open", "Open gates" ), new CentralButton( "close", "Close gates" ), STOP ),
            "CentralJalousie", List.of( new CentralButton( "FullUp", "Raise blinds" ), new CentralButton( "FullDown", "Lower blinds" ),
                    new CentralButton( "shade", "Shade" ), new CentralButton( "auto", "Enable automatic shading" ),
                    new CentralButton( "NoAuto", "Disable automatic shading" ), STOP ),
            "CentralLightController", List.of( new CentralButton( "on", "Turn lights on" ), new CentralButton( "reset", "Reset lighting" ) ) );

    static List< CentralButton > forType( String type )
    {
        return BY_TYPE.getOrDefault( type, List.of() );
    }
}
