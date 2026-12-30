package mx.salter.api.manifest;

import jakarta.persistence.LockModeType;
import java.time.LocalDate;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ManifestRepository extends JpaRepository<Manifest, Long> {

    @EntityGraph(attributePaths = {"shift", "sender", "createdBy", "shippingRoute"})
    @Query("""
            select m from Manifest m
            where (:status is null or m.status = :status)
              and (:shiftId is null or m.shift.id = :shiftId)
              and (:senderId is null or m.sender.id = :senderId or exists (
                    select 1 from ManifestGuide mg where mg.manifest = m and mg.guide.sender.id = :senderId))
              and (:createdById is null or m.createdBy.id = :createdById)
              and (:routeId is null or m.shippingRoute.id = :routeId)
              and m.operationDate >= :from and m.operationDate <= :to
            """)
    Page<Manifest> search(@Param("status") Manifest.Status status, @Param("shiftId") Long shiftId,
                          @Param("senderId") Long senderId, @Param("routeId") Long routeId, @Param("createdById") Long createdById,
                          @Param("from") LocalDate from, @Param("to") LocalDate to, Pageable pageable);

    /** Manifiesto en preparación de una ruta (a lo más uno, por índice único parcial). */
    @Query("select m from Manifest m where m.shippingRoute.id = :routeId and m.status = mx.salter.api.manifest.Manifest.Status.BORRADOR")
    Optional<Manifest> findOpenByRoute(@Param("routeId") Long routeId);

    @EntityGraph(attributePaths = {"shift", "sender", "createdBy", "closedBy", "authorizedBy", "shippingRoute", "guides", "guides.guide"})
    @Query("select m from Manifest m where m.id = :id")
    Optional<Manifest> findDetailed(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from Manifest m where m.id = :id")
    Optional<Manifest> lockById(@Param("id") Long id);
}
