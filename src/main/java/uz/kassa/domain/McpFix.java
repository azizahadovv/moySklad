package uz.kassa.domain;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/** 🤖 MCP tuzatishi (V47): PREVIEW → PENDING (Telegram'da ✅ kutadi) → APPLIED / FAILED, yoki REJECTED / EXPIRED. */
@Entity @Table(name = "mcp_fix")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class McpFix {

    public static final String PREVIEW = "PREVIEW", PENDING = "PENDING", APPROVED = "APPROVED", APPLIED = "APPLIED",
            REJECTED = "REJECTED", EXPIRED = "EXPIRED", FAILED = "FAILED";

    @Id @Column(length = 12) private String id;
    @Column(nullable = false, length = 24) private String action;
    @Column(nullable = false, columnDefinition = "text") private String target;
    @Column(columnDefinition = "text") private String params;
    @Column(nullable = false, columnDefinition = "text") private String preview;
    @Column(length = 64) private String fingerprint;
    @Column(nullable = false, length = 10) private String status;
    @Column(name = "requested_by") private Long requestedBy;
    @Column(name = "approved_by") private Long approvedBy;
    @Column(name = "tg_chat") private Long tgChat;
    @Column(name = "tg_msg") private Integer tgMsg;
    @Column(columnDefinition = "text") private String result;
    @Builder.Default @Column(name = "created_at", nullable = false) private Instant createdAt = Instant.now();
    @Column(name = "expires_at", nullable = false) private Instant expiresAt;
    @Builder.Default @Column(name = "updated_at", nullable = false) private Instant updatedAt = Instant.now();
}
