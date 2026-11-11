package uz.kassa.mcp;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.McpToken;
import uz.kassa.domain.Role;
import uz.kassa.repo.AppUserRepo;
import uz.kassa.repo.McpTokenRepo;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * 🤖 MCP kirish kalitlari (spec §5): kalitning o'zi bir marta ko'rsatiladi, bazada faqat SHA-256 xeshi.
 * Muddati 90 kun; egasi faol SuperAdmin bo'lishi shart (rol olinsa kalit darhol ishlamaydi).
 */
@Service
@RequiredArgsConstructor
public class McpTokenService {

    public static final Duration TTL = Duration.ofDays(90);
    private static final SecureRandom RND = new SecureRandom();

    private final McpTokenRepo repo;
    private final AppUserRepo users;

    /** Claude Code uchun kalit (botda «🔑 Yangi kalit»). */
    public String issueKey(long userId, String name) { return issue(McpToken.KEY, userId, null, name, "kn_"); }

    /** claude.ai OAuth ulanishi uchun kalit. */
    public String issueOAuth(long userId, String clientId, String name) { return issue(McpToken.OAUTH, userId, clientId, name, "kno_"); }

    private String issue(String kind, long userId, String clientId, String name, String prefix) {
        String plain = prefix + random(30);
        repo.save(McpToken.builder().tokenHash(sha256(plain)).kind(kind).userId(userId).clientId(clientId)
                .name(name == null ? null : name.substring(0, Math.min(120, name.length())))
                .expiresAt(Instant.now().plus(TTL)).build());
        return plain;
    }

    public Optional<McpPrincipal> authenticate(String bearer) {
        if (bearer == null || bearer.isBlank()) return Optional.empty();
        Optional<McpToken> t = repo.findByTokenHash(sha256(bearer.trim()));
        if (t.isEmpty() || t.get().isRevoked() || !t.get().getExpiresAt().isAfter(Instant.now())) return Optional.empty();
        Optional<AppUser> u = users.findById(t.get().getUserId());
        if (u.isEmpty() || !u.get().isActive() || u.get().getRole() != Role.SUPERADMIN) return Optional.empty();
        McpToken tok = t.get();
        Instant now = Instant.now();
        if (tok.getLastUsedAt() == null || tok.getLastUsedAt().isBefore(now.minusSeconds(60))) {
            tok.setLastUsedAt(now);
            repo.save(tok);
        }
        return Optional.of(new McpPrincipal(u.get().getId(), u.get().getFullName(), tok.getId()));
    }

    public void revoke(long tokenId) {
        repo.findById(tokenId).ifPresent(t -> { t.setRevoked(true); repo.save(t); });
    }

    public List<McpToken> active() {
        Instant now = Instant.now();
        return repo.findByRevokedFalseOrderByCreatedAtDesc().stream().filter(t -> t.getExpiresAt().isAfter(now)).toList();
    }

    /** Amaldagi kaliti bor OAuth mijozlari (ro'yxatni tozalashda ular o'chirilmaydi). */
    public java.util.Set<String> usedClientIds() {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (McpToken t : active()) if (t.getClientId() != null) out.add(t.getClientId());
        return out;
    }

    static String random(int bytes) {
        byte[] b = new byte[bytes];
        RND.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    public static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
