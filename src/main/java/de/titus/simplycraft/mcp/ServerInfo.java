package de.titus.simplycraft.mcp;

import de.titus.simplycraft.server.ServerConfig;

public record ServerInfo(
        String id,
        String name,
        String loader,
        String gameVersion
) {
    static ServerInfo from(ServerConfig config) {
        return new ServerInfo(config.getId(), config.getName(), config.getLoader(), config.getGameVersion());
    }
}
