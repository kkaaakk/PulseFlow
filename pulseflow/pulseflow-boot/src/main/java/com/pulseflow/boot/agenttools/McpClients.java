package com.pulseflow.boot.agenttools;

import com.pulseflow.boot.web.LocalAuthProperties;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;

/** A dedicated credential grants one operator's scope. Never mint a browser or Agent session. */
@Component
@ConfigurationProperties("pulseflow.mcp")
@RequiredArgsConstructor
public class McpClients {
    public static final String HEADER = "X-MCP-Token";
    private static final Pattern TOKEN = Pattern.compile("[a-zA-Z0-9_-]{32,128}");
    private final LocalAuthProperties directory;
    @Value("${pulseflow.agent.internal-token:}")
    private String internalToken;
    @Getter @Setter
    private List<Client> clients = List.of();

    @Getter @Setter
    public static class Client {
        private String token;
        private Long operatorId;
        private boolean enabled = true;
        private boolean write;
        private Instant expiresAt;
    }

    record Principal(int clientIndex, long operatorId, boolean write) {}

    Principal authenticate(String token) {
        if (token == null || !TOKEN.matcher(token).matches() || matches(token, internalToken)
                || matches(token, directory.getAdminPassword()) || matches(token, directory.getOperatorPassword())) {
            throw denied();
        }
        int found = -1;
        for (int i = 0; i < clients.size(); i++) {
            if (matches(token, clients.get(i).token)) {
                if (found >= 0) throw denied(); // Fail closed even when a duplicate was revoked.
                found = i;
            }
        }
        if (found < 0) throw denied();
        Client client = clients.get(found);
        Long operator = client.operatorId;
        if (!client.enabled || operator == null || operator <= 0 || operator.equals(directory.getAdminId())
                || (client.expiresAt != null && !Instant.now().isBefore(client.expiresAt))) {
            throw denied();
        }
        boolean write = client.write && directory.isLocalEnabled() && operator.equals(directory.getOperatorId());
        return new Principal(found, operator, write);
    }

    private static boolean matches(String supplied, String expected) {
        return expected != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8));
    }

    private static AgentGatewayException denied() {
        return new AgentGatewayException(401, "unauthorized");
    }
}
