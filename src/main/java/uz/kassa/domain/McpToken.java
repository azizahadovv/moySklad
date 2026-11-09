package uz.kassa.domain;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/** 🤖 MCP kirish kaliti (V47): faqat SHA-256 xeshi saqlanadi. kind — KEY (Claude Code) yoki OAUTH (claude.ai). */
@Entity @Table(name = "mcp_token")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class McpToken {

    public static final String KEY = "KEY", OAUTH = "OAUTH";

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(name = "token_hash", nullable = false, unique = true, length = 64) private String tokenHash;
    @Column(nullable = false, length = 8) private String kind;
    @Column(length = 120) private String name;
    @Column(name = "user_id", nullable = false) private Long userId;
    @Column(name = "client_id", length = 64) private String clientId;
    @Builder.Default @Column(name = "created_at", nullable = false) private Instant createdAt = Instant.now();
    @Column(name = "last_used_at") private Instant lastUsedAt;
    @Column(name = "expires_at", nullable = false) private Instant expiresAt;
    @Builder.Default @Column(nullable = false) private boolean revoked = false;
}
