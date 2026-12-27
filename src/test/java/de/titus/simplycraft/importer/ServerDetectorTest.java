package de.titus.simplycraft.importer;

import de.titus.simplycraft.mods.ModFiles;
import de.titus.simplycraft.support.TestJars;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ServerDetectorTest {

    private final JsonMapper mapper = JsonMapper.builder().build();
    private final ServerDetector detector = new ServerDetector(new ModFiles(mapper), mapper);

    @TempDir
    Path dir;

    @Test
    void neoForgeVersionsMapToMinecraftVersions() {
        assertEquals("1.21.1", ServerDetector.neoForgeGameVersion("21.1.77"));
        assertEquals("1.21", ServerDetector.neoForgeGameVersion("21.0.167"));
        assertEquals("1.20.4", ServerDetector.neoForgeGameVersion("20.4.237"));
        assertNull(ServerDetector.neoForgeGameVersion("beta"));
    }

    @Test
    void neoForgeFromLibraries() throws Exception {
        Path args = Files.createDirectories(dir.resolve("libraries/net/neoforged/neoforge/21.1.77")).resolve("unix_args.txt");
        Files.writeString(args, "-cp x");
        Files.writeString(dir.resolve("win_args.txt"), "");
        var detection = detector.detect(dir);
        assertEquals("neoforge", detection.loader());
        assertEquals("1.21.1", detection.gameVersion());
        assertEquals("{java} -Xms{xms} -Xmx{xmx} @libraries/net/neoforged/neoforge/21.1.77/unix_args.txt nogui", detection.startCommand());
    }

    @Test
    void startScriptWinsAndModsAndLogFillTheGaps() throws Exception {
        Files.write(dir.resolve("custom-launcher.jar"), TestJars.jar("a"));
        Files.write(dir.resolve("other.jar"), TestJars.jar("b"));
        Files.writeString(dir.resolve("start.sh"), "#!/bin/sh\njava -Xmx6G -jar ./custom-launcher.jar nogui\n");
        Files.createDirectories(dir.resolve("mods"));
        Files.write(dir.resolve("mods/a.jar"), TestJars.jar(Map.of("quilt.mod.json", "{\"quilt_loader\": {\"id\": \"a\", \"version\": \"1\"}}")));
        Files.write(dir.resolve("mods/b.jar.disabled"), TestJars.jar(Map.of("quilt.mod.json", "{\"quilt_loader\": {\"id\": \"b\", \"version\": \"1\"}}")));
        Files.write(dir.resolve("mods/c.jar"), TestJars.jar(Map.of("fabric.mod.json", "{\"id\": \"c\"}")));
        Files.createDirectories(dir.resolve("logs"));
        Files.writeString(dir.resolve("logs/latest.log"), "[12:00:00] [Server thread/INFO]: Starting minecraft server version 1.20.4\n");

        var detection = detector.detect(dir);
        assertEquals("custom-launcher.jar", detection.launchFile());
        assertEquals("{java} -Xms{xms} -Xmx{xmx} -jar custom-launcher.jar nogui", detection.startCommand());
        assertEquals("quilt", detection.loader());
        assertEquals("1.20.4", detection.gameVersion());
        assertEquals(3, detection.mods());
        assertNull(detection.port());
        assertFalse(detection.eulaAccepted());
    }

    @Test
    void plainVanillaServer() throws Exception {
        Files.write(dir.resolve("server.jar"), TestJars.jar(Map.of("version.json", "{\"id\": \"1.21.4\"}")));
        var detection = detector.detect(dir);
        assertEquals("vanilla", detection.loader());
        assertEquals("1.21.4", detection.gameVersion());
        assertEquals("server.jar", detection.launchFile());
        assertNull(detection.startCommand());
    }
}
