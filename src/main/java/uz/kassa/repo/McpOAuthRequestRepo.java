package uz.kassa.repo;

import org.springframework.data.jpa.repository.JpaRepository;
import uz.kassa.domain.McpOAuthRequest;

import java.util.List;
import java.util.Optional;

public interface McpOAuthRequestRepo extends JpaRepository<McpOAuthRequest, String> {
    Optional<McpOAuthRequest> findByCodeHash(String codeHash);

    List<McpOAuthRequest> findByStatus(String status);
}
