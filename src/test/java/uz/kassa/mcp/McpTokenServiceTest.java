package uz.kassa.mcp;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import uz.kassa.domain.AppUser;
import uz.kassa.domain.McpToken;
import uz.kassa.domain.Role;
import uz.kassa.repo.AppUserRepo;
import uz.kassa.repo.McpTokenRepo;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** MCP kalitlari: faqat xesh saqlanadi, bekor qilingan/eskirgan/SuperAdmin bo'lmagan rad etiladi. */
class McpTokenServiceTest {

    McpTokenRepo repo;
    AppUserRepo users;
    McpTokenService svc;
    Map<String, McpToken> byHash = new HashMap<>();
    AppUser admin = AppUser.builder().id(5L).fullName("Aziz").role(Role.SUPERADMIN).build();

    @BeforeEach
    void setUp() {
        repo = mock(McpTokenRepo.class);
        users = mock(AppUserRepo.class);
        when(repo.save(any())).thenAnswer(inv -> {
            McpToken t = inv.getArgument(0);
            if (t.getId() == null) t.setId((long) (byHash.size() + 1));
            byHash.put(t.getTokenHash(), t);
            return t;
        });
        when(repo.findByTokenHash(anyString())).thenAnswer(inv -> Optional.ofNullable(byHash.get(inv.<String>getArgument(0))));
        when(users.findById(5L)).thenReturn(Optional.of(admin));
        svc = new McpTokenService(repo, users);
    }

    @Test
    void issuedKeyAuthenticatesAndHashOnlyStored() {
        String key = svc.issueKey(5L, "Claude Code");
        assertTrue(key.startsWith("kn_") && key.length() == 43, key);
        McpToken saved = byHash.values().iterator().next();
        assertEquals(64, saved.getTokenHash().length());
        assertNotEquals(key, saved.getTokenHash());
        assertTrue(saved.getTokenHash().matches("[0-9a-f]{64}"));
        assertEquals(McpToken.KEY, saved.getKind());
        assertTrue(saved.getExpiresAt().isAfter(Instant.now().plusSeconds(89L * 86400)));
        McpPrincipal p = svc.authenticate(key).orElseThrow();
        assertEquals(5L, p.userId());
        assertEquals("Aziz", p.userName());
        assertEquals(saved.getId(), p.tokenId());
        assertTrue(svc.authenticate(key + "x").isEmpty());
        assertTrue(svc.authenticate(null).isEmpty());
    }

    @Test
    void revokedOrExpiredTokenRejected() {
        String a = svc.issueKey(5L, "a"), b = svc.issueOAuth(5L, "client-1", "claude.ai");
        McpToken ta = byHash.get(McpTokenService.sha256(a)), tb = byHash.get(McpTokenService.sha256(b));
        assertEquals(McpToken.OAUTH, tb.getKind());
        assertEquals("client-1", tb.getClientId());
        when(repo.findById(ta.getId())).thenReturn(Optional.of(ta));
        svc.revoke(ta.getId());
        assertTrue(ta.isRevoked());
        assertTrue(svc.authenticate(a).isEmpty());
        tb.setExpiresAt(Instant.now().minusSeconds(1));
        assertTrue(svc.authenticate(b).isEmpty());
    }

    @Test
    void nonSuperAdminRejected() {
        String k = svc.issueKey(5L, "a");
        admin.setRole(Role.BUXGALTER);
        assertTrue(svc.authenticate(k).isEmpty());
        admin.setRole(Role.SUPERADMIN);
        admin.setActive(false);
        assertTrue(svc.authenticate(k).isEmpty());
    }
}
