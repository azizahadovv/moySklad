package uz.kassa.domain;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/** 🤖 claude.ai dinamik ro'yxatdan o'tgan OAuth mijozi (V47); redirectUris — JSON massiv. */
@Entity @Table(name = "mcp_oauth_client")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class McpOAuthClient {

    @Id @Column(name = "client_id", length = 64) private String clientId;
    @Column(length = 200) private String name;
    @Column(name = "redirect_uris", nullable = false, columnDefinition = "text") private String redirectUris;
    @Builder.Default @Column(name = "created_at", nullable = false) private Instant createdAt = Instant.now();
}
