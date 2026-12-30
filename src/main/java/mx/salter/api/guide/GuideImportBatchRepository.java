package mx.salter.api.guide;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface GuideImportBatchRepository extends JpaRepository<GuideImportBatch, Long> {
    Optional<GuideImportBatch> findBySenderIdAndFileKey(Long senderId, String fileKey);

    /** Serializa la importación y los movimientos entre preparaciones de un mismo archivo. */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select b from GuideImportBatch b where b.id = :id")
    Optional<GuideImportBatch> lockById(@org.springframework.data.repository.query.Param("id") Long id);
}
