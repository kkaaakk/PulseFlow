package com.pulseflow.boot.agenttools;

import com.pulseflow.boot.web.LocalAuthProperties;
import com.pulseflow.campaign.exception.CampaignConflictException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/** The database is consulted on every call. Neither the digest nor a bearer is part of a Client. */
@Service
@RequiredArgsConstructor
public class McpClients {
    public static final String HEADER = "X-MCP-Token";
    static final String METRICS = "metrics:read";
    static final String AUDIENCE = "audience:estimate";
    static final String CAMPAIGN = "campaign:read";
    static final String DRAFT = "draft:write";
    private static final Set<String> ALLOWED = Set.of(METRICS, AUDIENCE, CAMPAIGN, DRAFT);
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final SecureRandom RANDOM = new SecureRandom();
    private final LocalAuthProperties directory;
    private final JdbcTemplate db;
    @Value("${pulseflow.agent.internal-token:}")
    private String internalToken;

    public record Client(long id, String clientName, long operatorId, List<String> scopes,
                         boolean enabled, OffsetDateTime expiresAt, OffsetDateTime createdAt,
                         OffsetDateTime updatedAt, long createdBy, long updatedBy, long version,
                         long credentialVersion) {}
    public record Directory(List<Long> operatorIds, List<Client> clients) {}
    public record Settings(String clientName, Long operatorId, List<String> scopes, Boolean enabled,
                           OffsetDateTime expiresAt, Long version) {}
    public record Rotation(Long version) {}
    public record Issued(Client client, String token) {
        @Override public String toString() { return "Issued[clientId=" + client.id() + "]"; }
    }

    private static final String SELECT = """
            SELECT id,client_name,operator_id,scopes,enabled,expires_at,created_at,updated_at,
                   created_by,updated_by,version,credential_version FROM mcp_client
            """;
    private static final RowMapper<Client> READ = (rs, row) -> {
        var scopes = rs.getString("scopes");
        List<String> grants = scopes.isEmpty() ? List.of() : List.of(scopes.split(",", -1));
        // A damaged row is effectively disabled. Do not let it break the directory
        // or prevent an administrator from revoking other clients.
        boolean valid = validScopes(grants);
        return new Client(rs.getLong("id"), rs.getString("client_name"), rs.getLong("operator_id"),
                valid ? grants : List.of(), valid && rs.getInt("enabled") == 1,
                atShanghai(rs.getObject("expires_at", LocalDateTime.class)),
                atShanghai(rs.getObject("created_at", LocalDateTime.class)),
                atShanghai(rs.getObject("updated_at", LocalDateTime.class)),
                rs.getLong("created_by"), rs.getLong("updated_by"), rs.getLong("version"),
                rs.getLong("credential_version"));
    };

    Client authenticate(String token) {
        if (token == null || !token.matches("[a-f0-9]{64}") || matches(token, internalToken)
                || matches(token, directory.getAdminPassword()) || matches(token, directory.getOperatorPassword())) {
            throw denied();
        }
        var matches = db.query(SELECT + " WHERE token_hash=?", READ, digest(token));
        if (matches.size() != 1) throw denied();
        return matches.get(0);
    }

    void requireActive(Client client) {
        if (!client.enabled() || !activeOperator(client.operatorId())
                || client.expiresAt() != null && !client.expiresAt().isAfter(OffsetDateTime.now())) {
            throw denied();
        }
    }

    Directory list() {
        Long operator = directory.getOperatorId();
        return new Directory(activeOperator(operator) ? List.of(operator) : List.of(),
                db.query(SELECT + " ORDER BY id", READ));
    }

    @Transactional
    public Issued create(long admin, Settings input) {
        validate(input);
        if (input.version() != null || !activeOperator(input.operatorId())) throw new IllegalArgumentException();
        String token = generate();
        String hash = digest(token);
        var now = LocalDateTime.now(SHANGHAI);
        db.update("""
                INSERT INTO mcp_client(client_name,operator_id,token_hash,scopes,enabled,expires_at,
                                       created_at,updated_at,created_by,updated_by)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, input.clientName().strip(), input.operatorId(), hash, String.join(",", input.scopes()),
                input.enabled(), expiry(input), now, now, admin, admin);
        return new Issued(db.queryForObject(SELECT + " WHERE token_hash=?", READ, hash), token);
    }

    @Transactional
    public Client update(long admin, long id, Settings input) {
        validate(input);
        if (input.version() == null || (input.enabled() && !activeOperator(input.operatorId()))) {
            throw new IllegalArgumentException();
        }
        // The operator binding is immutable. A change of principal requires a fresh credential.
        int changed = db.update("""
                UPDATE mcp_client SET client_name=?,scopes=?,enabled=?,expires_at=?,
                       updated_at=?,updated_by=?,version=version+1
                WHERE id=? AND operator_id=? AND version=?
                """, input.clientName().strip(), String.join(",", input.scopes()), input.enabled(),
                expiry(input), LocalDateTime.now(SHANGHAI), admin, id, input.operatorId(), input.version());
        return updated(id, changed);
    }

    @Transactional
    public Issued rotate(long admin, long id, Rotation rotation) {
        if (rotation.version() == null) throw new IllegalArgumentException();
        String token = generate();
        int changed = db.update("""
                UPDATE mcp_client SET token_hash=?,credential_version=credential_version+1,
                       version=version+1,updated_at=?,updated_by=? WHERE id=? AND version=?
                """, digest(token), LocalDateTime.now(SHANGHAI), admin, id, rotation.version());
        return new Issued(updated(id, changed), token);
    }

    private Client updated(long id, int changed) {
        if (changed != 1) throw new CampaignConflictException("客户端不存在、绑定错误或版本已变化，请刷新");
        return db.queryForObject(SELECT + " WHERE id=?", READ, id);
    }

    private boolean activeOperator(Long id) {
        // describe() has a fallback for historic users. Only a real login in the directory may be delegated.
        return directory.isLocalEnabled() && id != null && id > 0 && id.equals(directory.getOperatorId())
                && !id.equals(directory.getAdminId()) && directory.getOperatorPassword() != null
                && !directory.getOperatorPassword().isBlank();
    }

    private static boolean validScopes(List<String> scopes) {
        return scopes != null && scopes.size() <= ALLOWED.size()
                && scopes.stream().allMatch(scope -> scope != null && ALLOWED.contains(scope))
                && scopes.stream().distinct().count() == scopes.size();
    }

    private static void validate(Settings input) {
        if (input.clientName() == null || input.clientName().length() > 64
                || !McpCampaignService.validName(input.clientName())
                || input.operatorId() == null || input.enabled() == null || !validScopes(input.scopes())) {
            throw new IllegalArgumentException();
        }
    }

    private static OffsetDateTime atShanghai(LocalDateTime time) {
        return time == null ? null : time.atZone(SHANGHAI).toOffsetDateTime();
    }

    private static LocalDateTime expiry(Settings input) {
        if (input.expiresAt() == null) return null;
        var expiry = input.expiresAt().atZoneSameInstant(SHANGHAI).toLocalDateTime();
        if (expiry.getYear() < 1000 || expiry.getYear() > 9999) throw new IllegalArgumentException();
        return expiry.withNano(0);
    }

    private static String generate() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    static String digest(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static boolean matches(String supplied, String expected) {
        return expected != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8));
    }

    private static AgentGatewayException denied() {
        return new AgentGatewayException(401, "unauthorized");
    }
}
