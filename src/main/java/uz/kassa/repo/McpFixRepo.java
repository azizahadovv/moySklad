package uz.kassa.repo;

import org.springframework.data.jpa.repository.JpaRepository;
import uz.kassa.domain.McpFix;

import java.util.List;
import java.util.Optional;

public interface McpFixRepo extends JpaRepository<McpFix, String> {
    List<McpFix> findTop10ByStatusInOrderByUpdatedAtDesc(java.util.Collection<String> statuses);

    List<McpFix> findByStatusIn(java.util.Collection<String> statuses);
}
