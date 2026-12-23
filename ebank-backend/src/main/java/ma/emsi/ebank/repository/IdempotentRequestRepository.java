package ma.emsi.ebank.repository;

import ma.emsi.ebank.entity.IdempotentRequest;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;

@Repository
public interface IdempotentRequestRepository extends JpaRepository<IdempotentRequest, String> {
    void deleteByExpiresAtBefore(LocalDateTime now);
}
