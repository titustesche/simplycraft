package de.titus.simplycraft.mods;

import de.titus.simplycraft.server.CreateServerRequest;
import de.titus.simplycraft.server.ServerService;
import de.titus.simplycraft.server.UpdateServerRequest;
import de.titus.simplycraft.support.FakeHttpServer;
import de.titus.simplycraft.support.IntegrationTest;
import de.titus.simplycraft.support.TestJars;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ModIntegrationTest extends IntegrationTest {

    private static final byte[] SODIUM = TestJars.jar("sodium");
    private static final byte[] FABRIC_API = TestJars.jar("fabric-api");

    @Autowired
    ServerService servers;

    @BeforeAll
    static void fakeModrinth() {
        String base = FAKE.url();
        FAKE.json("/modrinth/search", """
                {"hits": [{"project_id": "AANobbMI", "slug": "sodium", "title": "Sodium", "description": "Fast", "author": "jellysquid3",
                           "downloads": 1234567, "icon_url": null, "categories": ["fabric", "optimization"], "versions": ["1.21.1"],
                           "server_side": "optional", "latest_version": "abc"}],
                 "offset": 0, "limit": 20, "total_hits": 1}""");
        FAKE.json("/modrinth/project/AANobbMI", """
                {"id": "AANobbMI", "slug": "sodium", "title": "Sodium", "description": "Fast", "icon_url": "https://cdn.example/sodium.png"}""");
        FAKE.json("/modrinth/project/P7dR8mSH", """
                {"id": "P7dR8mSH", "slug": "fabric-api", "title": "Fabric API", "description": "Core", "icon_url": null}""");
        FAKE.json("/modrinth/project/AANobbMI/version", """
                [{"id": "beta1", "project_id": "AANobbMI", "name": "Sodium beta", "version_number": "0.7.0-beta", "version_type": "beta",
                  "game_versions": ["1.21.1"], "loaders": ["fabric"], "files": [], "dependencies": []},
                 {"id": "sod061", "project_id": "AANobbMI", "name": "Sodium 0.6.1", "version_number": "0.6.1", "version_type": "release",
                  "game_versions": ["1.21.1"], "loaders": ["fabric"],
                  "files": [{"url": "%1$s/cdn/sodium-fabric-0.6.1.jar", "filename": "sodium-fabric-0.6.1.jar", "primary": true, "size": %2$d,
                             "hashes": {"sha1": "%3$s"}}],
                  "dependencies": [{"project_id": "P7dR8mSH", "version_id": null, "dependency_type": "required"},
                                   {"project_id": "Lithium0", "version_id": null, "dependency_type": "optional"}]}]"""
                .formatted(base, SODIUM.length, TestJars.sha1(SODIUM)));
        FAKE.json("/modrinth/project/P7dR8mSH/version", """
                [{"id": "fapi1", "project_id": "P7dR8mSH", "name": "Fabric API", "version_number": "0.105.0", "version_type": "release",
                  "game_versions": ["1.21.1"], "loaders": ["fabric"],
                  "files": [{"url": "%1$s/cdn/fabric-api-0.105.0.jar", "filename": "fabric-api-0.105.0.jar", "primary": true, "size": %2$d,
                             "hashes": {"sha1": "%3$s"}}],
                  "dependencies": []}]"""
                .formatted(base, FABRIC_API.length, TestJars.sha1(FABRIC_API)));
        FAKE.bytes("/cdn/sodium-fabric-0.6.1.jar", SODIUM);
        FAKE.bytes("/cdn/fabric-api-0.105.0.jar", FABRIC_API);
    }

    @Test
    void recognisesUploadedModsAndOffersOnlyNewerReleases() throws Exception {
        String id = fabricServer("Mods Updates");
        byte[] old = TestJars.jar("sodium-0.5.0");
        byte[] custom = TestJars.jar("my-own-mod");
        String base = FAKE.url();
        // Modrinth knows the old Sodium file; its newest build for fabric 1.21.1 is a beta, so the newest release is offered
        FAKE.json("/modrinth/version_files", """
                {"%s": {"id": "sod050", "project_id": "AANobbMI", "name": "Sodium 0.5.0", "version_number": "0.5.0", "version_type": "release",
                        "game_versions": ["1.21.1"], "loaders": ["fabric"], "date_published": "2024-01-01T00:00:00Z", "files": [], "dependencies": []}}"""
                .formatted(TestJars.sha1(old)));
        FAKE.json("/modrinth/version_files/update", """
                {"%s": {"id": "beta1", "project_id": "AANobbMI", "name": "Sodium beta", "version_number": "0.7.0-beta", "version_type": "beta",
                        "game_versions": ["1.21.1"], "loaders": ["fabric"], "date_published": "2025-06-01T00:00:00Z", "files": [], "dependencies": []}}"""
                .formatted(TestJars.sha1(old)));
        FAKE.json("/modrinth/projects", """
                [{"id": "AANobbMI", "slug": "sodium", "title": "Sodium", "description": "Fast", "icon_url": "https://cdn.example/sodium.png"}]""");
        FAKE.json("/modrinth/version/sod061", """
                {"id": "sod061", "project_id": "AANobbMI", "name": "Sodium 0.6.1", "version_number": "0.6.1", "version_type": "release",
                 "game_versions": ["1.21.1"], "loaders": ["fabric"],
                 "files": [{"url": "%1$s/cdn/sodium-fabric-0.6.1.jar", "filename": "sodium-fabric-0.6.1.jar", "primary": true, "size": %2$d,
                            "hashes": {"sha1": "%3$s"}}],
                 "dependencies": []}""".formatted(base, SODIUM.length, TestJars.sha1(SODIUM)));

        mvc.perform(multipart("/api/servers/{id}/mods", id)
                        .file(new MockMultipartFile("files", "sodium-old.jar", "application/java-archive", old))
                        .file(new MockMultipartFile("files", "custom.jar", "application/java-archive", custom)))
                .andExpect(status().isOk());

        mvc.perform(get("/api/servers/{id}/modrinth/updates", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.detected").value(1))
                .andExpect(jsonPath("$.note").doesNotExist())
                .andExpect(jsonPath("$.unknown[0]").value("custom.jar"))
                .andExpect(jsonPath("$.updates.length()").value(1))
                .andExpect(jsonPath("$.updates[0].fileName").value("sodium-old.jar"))
                .andExpect(jsonPath("$.updates[0].currentVersion").value("0.5.0"))
                .andExpect(jsonPath("$.updates[0].versionId").value("sod061"))
                .andExpect(jsonPath("$.mods[1].fileName").value("sodium-old.jar"))
                .andExpect(jsonPath("$.mods[1].modrinth.title").value("Sodium"))
                .andExpect(jsonPath("$.mods[1].modrinth.versionNumber").value("0.5.0"));

        FakeHttpServer.Request update = FAKE.requests.stream().filter(r -> r.uri().equals("/modrinth/version_files/update")).reduce((a, b) -> b).orElseThrow();
        assertTrue(update.bodyText().contains("\"loaders\":[\"fabric\"]"), update.bodyText());
        assertTrue(update.bodyText().contains("\"game_versions\":[\"1.21.1\"]"), update.bodyText());

        // Disabling keeps the answer of Modrinth (same files), the update now points to the renamed file
        mvc.perform(patch("/api/servers/{id}/mods/{file}", id, "sodium-old.jar").contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                .andExpect(status().isOk());
        long lookups = FAKE.requests.stream().filter(r -> r.uri().startsWith("/modrinth/version_files")).count();
        mvc.perform(get("/api/servers/{id}/modrinth/updates", id))
                .andExpect(jsonPath("$.detected").value(0))
                .andExpect(jsonPath("$.updates[0].fileName").value("sodium-old.jar.disabled"));
        assertEquals(lookups, FAKE.requests.stream().filter(r -> r.uri().startsWith("/modrinth/version_files")).count());

        // The update replaces the old file and keeps the mod disabled
        mvc.perform(post("/api/servers/{id}/modrinth/install", id).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"projectId\":\"AANobbMI\",\"versionId\":\"sod061\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.installed[0].fileName").value("sodium-fabric-0.6.1.jar.disabled"))
                .andExpect(jsonPath("$.installed[0].enabled").value(false));
        var mods = servers.dir(id).resolve("mods");
        assertFalse(Files.exists(mods.resolve("sodium-old.jar.disabled")));
        assertArrayEquals(SODIUM, Files.readAllBytes(mods.resolve("sodium-fabric-0.6.1.jar.disabled")));
    }

    @Test
    void listsWhatTheJarSaysAboutItself() throws Exception {
        String id = fabricServer("Mods Metadata");
        byte[] lithium = TestJars.jar(java.util.Map.of("fabric.mod.json", "{\"id\": \"lithium\", \"name\": \"Lithium\", \"version\": \"0.13.0\"}"));
        byte[] create = TestJars.jar(java.util.Map.of(
                "META-INF/mods.toml", "modLoader=\"javafml\"\n[[mods]]\nmodId=\"create\"\nversion=\"${file.jarVersion}\"\ndisplayName=\"Create\"\n",
                "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nImplementation-Version: 0.5.1\n"));
        mvc.perform(multipart("/api/servers/{id}/mods", id)
                        .file(new MockMultipartFile("files", "lithium.jar", "application/java-archive", lithium))
                        .file(new MockMultipartFile("files", "create.jar", "application/java-archive", create)))
                .andExpect(status().isOk());

        mvc.perform(get("/api/servers/{id}/mods", id))
                .andExpect(jsonPath("$[0].metadata.name").value("Create"))
                .andExpect(jsonPath("$[0].metadata.version").value("0.5.1"))
                .andExpect(jsonPath("$[0].metadata.loader").value("forge"))
                .andExpect(jsonPath("$[1].metadata.id").value("lithium"))
                .andExpect(jsonPath("$[1].metadata.loader").value("fabric"));
    }

    @Test
    void updateCheckNeedsLoaderAndVersion() throws Exception {
        String id = servers.create(new CreateServerRequest("Mods No Version", null, null, null)).getId();
        servers.update(id, new UpdateServerRequest(null, null, null, null, null, null, null, "fabric", null));
        mvc.perform(get("/api/servers/{id}/modrinth/updates", id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.updates.length()").value(0))
                .andExpect(jsonPath("$.note").value(org.hamcrest.Matchers.containsString("Minecraft-Version")));
    }

    private String fabricServer(String name) {
        String id = servers.create(new CreateServerRequest(name, null, null, null)).getId();
        servers.update(id, new UpdateServerRequest(null, null, null, null, null, null, null, "fabric", "1.21.1"));
        return id;
    }

    @Test
    void uploadToggleAndDelete() throws Exception {
        String id = fabricServer("Mods Upload");
        mvc.perform(multipart("/api/servers/{id}/mods", id)
                        .file(new MockMultipartFile("files", "../../evil name.jar", "application/java-archive", TestJars.jar("a")))
                        .file(new MockMultipartFile("files", "worldedit.jar", "application/java-archive", TestJars.jar("b"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2));

        var mods = servers.dir(id).resolve("mods");
        assertTrue(Files.isRegularFile(mods.resolve("evil_name.jar")));
        assertFalse(Files.exists(servers.dir(id).resolve("evil name.jar")));

        mvc.perform(patch("/api/servers/{id}/mods/{file}", id, "worldedit.jar").contentType(MediaType.APPLICATION_JSON).content("{\"enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.fileName").value("worldedit.jar.disabled"));
        assertTrue(Files.exists(mods.resolve("worldedit.jar.disabled")));

        mvc.perform(get("/api/servers/{id}/mods", id))
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[1].name").value("worldedit"));

        mvc.perform(delete("/api/servers/{id}/mods/{file}", id, "worldedit.jar.disabled")).andExpect(status().isNoContent());
        mvc.perform(delete("/api/servers/{id}/mods/{file}", id, "..%2Fsimplycraft.json")).andExpect(status().is4xxClientError());
        assertTrue(Files.exists(servers.dir(id).resolve("simplycraft.json")));
    }

    @Test
    void rejectsNonJarUploads() throws Exception {
        String id = fabricServer("Mods Reject");
        mvc.perform(multipart("/api/servers/{id}/mods", id)
                        .file(new MockMultipartFile("files", "script.sh", "text/plain", "echo".getBytes())))
                .andExpect(status().isBadRequest());
    }

    @Test
    void searchFiltersByLoaderAndVersion() throws Exception {
        String id = fabricServer("Mods Search");
        mvc.perform(get("/api/servers/{id}/modrinth/search", id).param("query", "sod"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total_hits").value(1))
                .andExpect(jsonPath("$.hits[0].project_id").value("AANobbMI"));

        FakeHttpServer.Request request = FAKE.requests.stream().filter(r -> r.uri().startsWith("/modrinth/search")).reduce((a, b) -> b).orElseThrow();
        String uri = URLDecoder.decode(request.uri(), StandardCharsets.UTF_8);
        assertTrue(uri.contains("query=sod"), uri);
        assertTrue(uri.contains("[\"categories:fabric\"]"), uri);
        assertTrue(uri.contains("[\"versions:1.21.1\"]"), uri);
        assertTrue(uri.contains("server_side:required"), uri);
        assertEquals("titustesche/simplycraft/1.0", request.headers().get("User-agent").getFirst());
    }

    @Test
    void installsNewestReleaseWithRequiredDependencies() throws Exception {
        String id = fabricServer("Mods Modrinth");
        mvc.perform(post("/api/servers/{id}/modrinth/install", id).contentType(MediaType.APPLICATION_JSON).content("{\"projectId\":\"AANobbMI\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.installed.length()").value(2))
                .andExpect(jsonPath("$.installed[0].fileName").value("sodium-fabric-0.6.1.jar"))
                .andExpect(jsonPath("$.installed[0].modrinth.title").value("Sodium"))
                .andExpect(jsonPath("$.installed[1].modrinth.title").value("Fabric API"));

        var mods = servers.dir(id).resolve("mods");
        assertArrayEquals(SODIUM, Files.readAllBytes(mods.resolve("sodium-fabric-0.6.1.jar")));
        assertArrayEquals(FABRIC_API, Files.readAllBytes(mods.resolve("fabric-api-0.105.0.jar")));

        // Second install of the same mod: dependency already there
        mvc.perform(post("/api/servers/{id}/modrinth/install", id).contentType(MediaType.APPLICATION_JSON).content("{\"projectId\":\"AANobbMI\"}"))
                .andExpect(jsonPath("$.installed.length()").value(1))
                .andExpect(jsonPath("$.skipped[0]").value("fabric-api-0.105.0.jar (bereits installiert)"));

        mvc.perform(get("/api/servers/{id}/mods", id))
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[1].modrinth.projectId").value("AANobbMI"));
    }

    @Test
    void installNeedsALoader() throws Exception {
        String id = servers.create(new CreateServerRequest("Mods Vanilla", null, null, null)).getId();
        mvc.perform(post("/api/servers/{id}/modrinth/install", id).contentType(MediaType.APPLICATION_JSON).content("{\"projectId\":\"AANobbMI\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("Mod-Loader")));
    }
}
