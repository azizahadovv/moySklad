package uz.kassa.repo;

import org.springframework.data.jpa.repository.JpaRepository;
import uz.kassa.domain.McpToken;

import java.util.List;
import java.util.Optional;

public interface McpTokenRepo extends JpaRepository<McpToken, Long> {
    Optional<McpToken> findByTokenHash(String tokenHash);

    List<McpToken> findByRevokedFalseOrderByCreatedAtDesc();
}
