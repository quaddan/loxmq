/*
 * Copyright 2026 Daniel Abbati and the loxmq contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package com.quaddan.iot.loxmq.boot;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A profile that is not one of loxmq's own: the Java version starts without
 * a word and without the settings of {@code staging} / {@code prod}; the
 * native program keeps the settings of the profile it was built with. loxmq
 * says so at start-up. Pure POJO test.
 */
class ApplicationProfileWarningTest
{
    @Test
    @DisplayName( "loxmq's own profiles — alone or in a list — give no warning" )
    void ownProfilesAreFine()
    {
        assertThat( Application.unknownProfileWarning( "dev" ) ).isNull();
        assertThat( Application.unknownProfileWarning( "staging" ) ).isNull();
        assertThat( Application.unknownProfileWarning( "prod" ) ).isNull();
        assertThat( Application.unknownProfileWarning( "test" ) ).isNull();
        assertThat( Application.unknownProfileWarning( "prod,site" ) ).isNull();
        assertThat( Application.unknownProfileWarning( "site, prod" ) ).isNull();
    }

    @Test
    @DisplayName( "no profile given — Quarkus applies its default — gives no warning" )
    void noProfileIsFine()
    {
        assertThat( Application.unknownProfileWarning( null ) ).isNull();
        assertThat( Application.unknownProfileWarning( " " ) ).isNull();
    }

    @Test
    @DisplayName( "a typo gives a warning that names the profile" )
    void typoIsReported()
    {
        assertThat( Application.unknownProfileWarning( "production" ) )
                .contains( "\"production\"" )
                .contains( "not one of loxmq's profiles" )
                // What happens is not the same for the two kinds of program: the message says both.
                .contains( "Java version then runs without the settings" )
                .contains( "native program keeps the settings of the profile it was built with" );
    }

    @Test
    @DisplayName( "a comment after the value, as systemd reads it, gives a warning" )
    void commentTakenAsPartOfTheValueIsReported()
    {
        assertThat( Application.unknownProfileWarning( "prod   # or staging" ) )
                .contains( "\"prod   # or staging\"" )
                .contains( "comment after the value" );
    }
}
