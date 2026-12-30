package mx.salter.api.preparation;

import jakarta.persistence.CascadeType;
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
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import lombok.Getter;
import lombok.Setter;
import mx.salter.api.guide.GuideImportBatch;
import mx.salter.api.guide.GuideImportService.IgnoredRow;
import mx.salter.api.manifest.Manifest;
import mx.salter.api.route.ShippingRoute;
import mx.salter.api.sender.Sender;
import mx.salter.api.user.User;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * Preparación de un manifiesto a partir de un Excel: las guías PROPUESTAS (importadas y agregadas a mano) antes de
 * generarlas. Vive en PostgreSQL desde que se sube el archivo; no consume folios de guía.
 */
@Entity
@Table(name = "manifest_preparations")
@Getter
@Setter
public class ManifestPreparation {
    public enum Status { EN_PREPARACION, CONFIRMADA, CANCELADA }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "batch_id")
    private GuideImportBatch batch;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "sender_id")
    private Sender sender;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "shipping_route_id")
    private ShippingRoute shippingRoute;

    @Column(name = "route_change_reason")
    private String routeChangeReason;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status = Status.EN_PREPARACION;

    /** RUTA que traen los renglones del archivo (ej. 74). */
    @Column(name = "file_route")
    private String fileRoute;

    private String notes;

    @Column(name = "default_destination")
    private String defaultDestination;

    @Column(name = "service_type")
    private String serviceType;

    @Column(name = "keep_lpn", nullable = false)
    private boolean keepLpn = true;

    @Column(name = "notes_from_file", nullable = false)
    private boolean notesFromFile = true;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "ignored_rows")
    private List<IgnoredRow> ignoredRows;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "manifest_id")
    private Manifest manifest;

    @Column(name = "cancel_reason")
    private String cancelReason;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "created_by")
    private User createdBy;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "updated_by")
    private User updatedBy;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "confirmed_by")
    private User confirmedBy;

    @Column(name = "confirmed_at")
    private Instant confirmedAt;

    /** Se incrementa a mano en cada guardado (también al cambiar un renglón): detecta ediciones simultáneas. */
    @Column(nullable = false)
    private long version;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @OneToMany(mappedBy = "preparation", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("position, id")
    private List<PreparationRow> rows = new ArrayList<>();

    /** Identificador visible. No es el número del manifiesto ni un folio de guía. */
    public String number() {
        return "PREP-%06d".formatted(id);
    }
}
