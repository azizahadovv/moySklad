package uz.kassa.repo;

import org.springframework.data.jpa.repository.JpaRepository;
import uz.kassa.domain.McpOAuthClient;

import java.util.List;
import java.util.Optional;

public interface McpOAuthClientRepo extends JpaRepository<McpOAuthClient, String> {
    // client_id bo'yicha findById yetarli
}
