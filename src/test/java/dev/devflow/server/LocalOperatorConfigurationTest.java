package dev.devflow.server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class LocalOperatorConfigurationTest {
    @Test
    void refusesTokenlessModeOnANonLoopbackBindOrWithForwardedHeaders() {
        assertThrows(IllegalArgumentException.class,
                () -> new PilotAuthentication("", "", true, "0.0.0.0", "none"));
        assertThrows(IllegalArgumentException.class,
                () -> new PilotAuthentication("", "", true, "127.0.0.1", "native"));
        assertTrue(new PilotAuthentication("", "", true, "127.0.0.1", "none").localOperator());
    }

    @Test
    void ordinaryServerStillRequiresOperatorToken() {
        assertThrows(IllegalArgumentException.class,
                () -> new PilotAuthentication("", "", false, "127.0.0.1", "none"));
        assertFalse(new PilotAuthentication("a".repeat(32), "", false, "127.0.0.1", "none").localOperator());
    }
}
