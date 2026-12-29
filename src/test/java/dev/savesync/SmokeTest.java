package dev.savesync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Scaffold smoke test: proves JUnit 5 is wired on the Java 21 test toolchain and that the
 * generated NeoForge 1.21.1 metadata still carries the fields FML requires.
 */
class SmokeTest {

    @Test
    @DisplayName("JUnit 5 runs on the Java 21 test toolchain")
    void junitFiveIsWired() {
        assertEquals(4, 2 + 2);
    }

    @Test
    @DisplayName("neoforge.mods.toml declares javafml, loaderVersion and modId=savesync")
    void modMetadataIsLoadable() throws Exception {
        try (InputStream in = SmokeTest.class.getResourceAsStream("/META-INF/neoforge.mods.toml")) {
            assertNotNull(in, "META-INF/neoforge.mods.toml must be on the test classpath");
            String toml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(toml.contains("modLoader=\"javafml\""),
                    "1.21.1 requires an explicit modLoader=\"javafml\"");
            assertTrue(toml.contains("loaderVersion="),
                    "1.21.1 requires an explicit loaderVersion");
            assertTrue(toml.contains("modId=\"savesync\""),
                    "modId must be savesync");
            assertTrue(toml.contains("version=\"0.1.0\""),
                    "mod_version placeholder must be expanded by processResources");
        }
    }
}
