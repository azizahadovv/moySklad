package uz.kassa.domain;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/** 🤖 /oauth/authorize so'rovi (V47): Telegram'da SuperAdmin tasdig'ini kutadi, keyin bir martalik kod beradi. */
@Entity @Table(name = "mcp_oauth_request")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class McpOAuthRequest {

    public static final String PENDING = "PENDING", APPROVED = "APPROVED", DENIED = "DENIED", USED = "USED";

    @Id @Column(length = 32) private String id;
    @Column(name = "client_id", nullable = false, length = 64) private String clientId;
    @Column(name = "redirect_uri", nullable = false, columnDefinition = "text") private String redirectUri;
    @Column(columnDefinition = "text") private String state;
    @Column(name = "code_challenge", nullable = false, length = 128) private String codeChallenge;
    @Column(name = "short_code", nullable = false, length = 8) private String shortCode;
    @Builder.Default @Column(nullable = false, length = 10) private String status = PENDING;
    @Column(name = "user_id") private Long userId;
    @Column(name = "code_hash", length = 64) private String codeHash;
    @Builder.Default @Column(name = "created_at", nullable = false) private Instant createdAt = Instant.now();
    @Column(name = "expires_at", nullable = false) private Instant expiresAt;
}
