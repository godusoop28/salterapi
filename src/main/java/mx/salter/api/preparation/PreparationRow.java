package mx.salter.api.preparation;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import java.util.List;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import mx.salter.api.common.AddressDto;
import mx.salter.api.guide.GuideImportService.CommitPackage;
import mx.salter.api.guide.GuideImportService.TypeCount;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** Guía propuesta de una preparación: importada del Excel o agregada a mano. */
@Entity
@Table(name = "manifest_preparation_rows")
@Getter
@Setter
public class PreparationRow {
    public enum Source { EXCEL, MANUAL }

    /** Lo que el usuario ve y edita. La cantidad puede quedar vacía mientras captura. */
    public record Item(String type, Integer quantity) {}

    public record Data(String clientName, AddressDto address, String orders, String route, String subRoute, String destinationCode,
                       List<Item> items, List<CommitPackage> packages, String notes, boolean allowDuplicateOrder, String routeChangeReason,
                       /** Cliente del catálogo del que esta guía registra una sucursal nueva. */
                       Long branchOfId) {
        public int pieces() {
            return items == null ? 0 : items.stream().mapToInt(i -> i.quantity() == null ? 0 : i.quantity()).sum();
        }

        Data withRouteReason(String reason) {
            return new Data(clientName, address, orders, route, subRoute, destinationCode, items, packages, notes, allowDuplicateOrder, reason, branchOfId);
        }
    }

    /** Lo que traía el archivo, sin tocar: sirve para comparar y para volver al dato original. */
    public record Origin(int pieces, List<TypeCount> types, List<String> orders, String addressText, String matchType,
                         List<Long> suggestionIds, Integer branch, int branchCount, List<String> warnings, String fileNotes) {}

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "preparation_id")
    private ManifestPreparation preparation;

    /** Identificador de la guía que se generará: reintentar la confirmación no la duplica. */
    @Column(name = "request_id", nullable = false)
    private UUID requestId;

    @Column(nullable = false)
    private int position;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Source source;

    @Column(nullable = false)
    private boolean included = true;

    @Column(name = "recipient_id")
    private Long recipientId;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    private Data data;

    @JdbcTypeCode(SqlTypes.JSON)
    private Origin origin;

    @Column(name = "guide_id")
    private Long guideId;
}
