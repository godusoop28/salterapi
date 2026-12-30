package mx.salter.api.preparation;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ManifestPreparationRepository extends JpaRepository<ManifestPreparation, Long> {

    @EntityGraph(attributePaths = {"batch", "sender", "shippingRoute", "createdBy", "updatedBy", "manifest"})
    @Query("""
            select p from ManifestPreparation p
            where (:status is null or p.status = :status)
              and (:senderId is null or p.sender.id = :senderId)
              and (:routeId is null or p.shippingRoute.id = :routeId)
              and (:userId is null or p.createdBy.id = :userId)
              and p.updatedAt >= :from and p.updatedAt < :to
            """)
    Page<ManifestPreparation> search(@Param("status") ManifestPreparation.Status status, @Param("senderId") Long senderId,
                                     @Param("routeId") Long routeId, @Param("userId") Long userId,
                                     @Param("from") Instant from, @Param("to") Instant to, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from ManifestPreparation p where p.id = :id")
    Optional<ManifestPreparation> lockById(@Param("id") Long id);

    List<ManifestPreparation> findByBatchIdOrderById(Long batchId);
}
