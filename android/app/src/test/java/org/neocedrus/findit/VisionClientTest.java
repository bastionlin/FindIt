package org.neocedrus.findit;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public final class VisionClientTest {
    @Test
    public void acceptsHttpsAndPrivateDebugUrls() {
        var remote = VisionClient.Settings.parse("https://findit.example.org/", " abc-123 ");
        assertEquals("https://findit.example.org", remote.url());
        assertEquals("abc-123", remote.code());

        var lan = VisionClient.Settings.parse("http://192.168.1.25:8765/", "");
        assertEquals("http://192.168.1.25:8765", lan.url());
    }

    @Test
    public void rejectsPublicHttpAndInvalidAccessCodes() {
        assertThrows(IllegalArgumentException.class,
                () -> VisionClient.Settings.parse("http://example.com:8765", "token"));
        assertThrows(IllegalArgumentException.class,
                () -> VisionClient.Settings.parse("192.168.1.25:8765", "token"));
        assertThrows(IllegalArgumentException.class,
                () -> VisionClient.Settings.parse("https://findit.example.org", "bad code"));
    }
}
