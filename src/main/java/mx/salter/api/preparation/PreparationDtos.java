package mx.salter.api.preparation;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import mx.salter.api.auth.AuthDtos.Ref;
import mx.salter.api.common.AddressDto;
import mx.salter.api.guide.GuideImportService.CommitPackage;
import mx.salter.api.guide.GuideImportService.IgnoredRow;
import mx.salter.api.guide.GuideImportService.TypeCount;
import mx.salter.api.recipient.RecipientDtos.RecipientDto;

public final class PreparationDtos {
    private PreparationDtos() {}

    // ─────────── Entrada ───────────

    public record ItemInput(
            @NotBlank(message = "Indica el tipo de bulto") @Size(max = 60) String type,
            /** Vacía mientras se captura; obligatoria para generar las guías. */
            @Min(value = 1, message = "La cantidad debe ser al menos 1") @Max(9999) Integer quantity) {}

    public record RowRequest(
            @NotNull Long version,
            /** Lo genera el navegador al agregar: repetir el envío no agrega dos veces la guía. */
            UUID requestId,
            Boolean included,
            /** Sucursal del catálogo; null = cliente o sucursal nueva con la dirección capturada. */
            Long recipientId,
            @NotBlank(message = "Falta el nombre del cliente") @Size(max = 120) String clientName,
            @Valid AddressDto address,
            @Size(max = 500) String orders,
            @Size(max = 20) String route,
            @Size(max = 20) String subRoute,
            @Pattern(regexp = "^([A-Za-z]{2,5})?$", message = "Destino: 2 a 5 letras") String destinationCode,
            @Size(max = 50) List<@Valid ItemInput> items,
            @Size(max = 1000) String notes,
            boolean allowDuplicateOrder,
            /** Sin {@code recipientId}: cliente del catálogo al que pertenece la sucursal nueva. */
            Long branchOfId) {}

    public record SettingsRequest(
            @NotNull Long version,
            @Size(max = 1000) String notes,
            @Pattern(regexp = "^([A-Za-z]{2,5})?$", message = "Destino: 2 a 5 letras") String defaultDestination,
            @Size(max = 30) String serviceType,
            boolean keepLpn,
            boolean notesFromFile) {}

    public record RouteRequest(@NotNull Long version, @NotNull(message = "Selecciona la ruta") Long shippingRouteId,
                               @Size(max = 500) String reason) {}

    public record OrderRequest(@NotNull Long version, @NotNull @Size(max = 2000) List<Long> rowIds) {}

    public record ConfirmRequest(@NotNull Long version,
                                 /** true: folios definitivos ahora (GUIDES_CONFIRM). false: provisionales en el manifiesto. */
                                 boolean assignFolios) {}

    public record CancelRequest(@NotNull Long version, @NotBlank(message = "Indica el motivo") @Size(max = 500) String reason) {}

    // ─────────── Salida ───────────

    public record Count(int guides, int orders, int pieces) {}

    /** El archivo original no cambia al agregar guías a mano: sus piezas se cuentan aparte. */
    public record Totals(
            /** Lo que traía el Excel en ESTA ruta. */
            Count original,
            Count excel, Count manual, Count total, int clients, int excluded, List<TypeCount> byType,
            /** Piezas del Excel completo (todas sus rutas), para comparar con lo que declara el archivo. */
            int batchOriginalPieces) {}

    public record RowDto(Long id, UUID requestId, int position, PreparationRow.Source source, boolean included, Long recipientId,
                         RecipientDto recipient, String clientName, AddressDto address, String orders, String route, String subRoute,
                         String destinationCode, List<PreparationRow.Item> items, List<CommitPackage> packages, String notes,
                         boolean allowDuplicateOrder, PreparationRow.Origin origin, List<RecipientDto> suggestions,
                         /** Impiden generar la guía. */
                         List<String> issues,
                         /** Para validación humana; no bloquean. */
                         List<String> warnings,
                         Long guideId, String folio, Long branchOfId) {}

    public record Sibling(Long id, String number, Ref shippingRoute, ManifestPreparation.Status status, int guides, int pieces) {}

    public record PreparationDto(Long id, String number, Long batchId, Ref sender, Ref shippingRoute, Long defaultShippingRouteId,
                                 String routeChangeReason, ManifestPreparation.Status status, String fileName, String load,
                                 String fileRoute, Integer declaredPackages, String notes, String defaultDestination, String serviceType,
                                 boolean keepLpn, boolean notesFromFile, List<IgnoredRow> ignoredRows, Ref manifest,
                                 String cancelReason, Ref createdBy, Instant createdAt, Ref updatedBy, Instant updatedAt,
                                 Ref confirmedBy, Instant confirmedAt, long version, List<RowDto> rows, Totals totals,
                                 List<Sibling> siblings, boolean canEdit, boolean canAssignFolios) {}

    public record PreparationSummary(Long id, String number, Ref sender, Ref shippingRoute, ManifestPreparation.Status status,
                                     String fileName, String load, Count total, int manualGuides, Ref manifest, Ref createdBy,
                                     Instant createdAt, Ref updatedBy, Instant updatedAt) {}

    /** {@code resumed}: el archivo ya se había subido y se continúa donde se quedó. */
    public record ImportResult(boolean resumed, List<String> messages, List<Sibling> preparations, PreparationDto current) {}
}
