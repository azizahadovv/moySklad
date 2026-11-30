package uz.kassa.repo;

import org.springframework.data.jpa.repository.JpaRepository;
import uz.kassa.domain.AdeskCatMap;

/** 📒 B5: MoySklad statyasi → Adesk statyasi jadvali (V48). */
public interface AdeskCatMapRepo extends JpaRepository<AdeskCatMap, String> {
}
