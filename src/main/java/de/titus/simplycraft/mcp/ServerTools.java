package de.titus.simplycraft.mcp;


import de.titus.simplycraft.server.ServerService;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
class ServerTools {

    private final ServerService servers;

    public ServerTools(ServerService servers) {
        this.servers = servers;
    }

    @McpTool(description = "Returns a list of all servers with names and id")
    public List<ServerInfo> getServers() {
        return this.servers.list().
                stream()
                .map(ServerInfo::from)
                .toList();
    }

    @McpTool(description = "Sends a command to a server specified by id")
    public String sendCommandToServer(String id) {
        return "This endpoint is still in development";
    }
}
