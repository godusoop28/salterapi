package mx.salter.api.preparation;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.time.LocalDate;
import java.util.List;
import mx.salter.api.auth.AuthDtos.Ref;
import mx.salter.api.common.PageResponse;
import mx.salter.api.preparation.PreparationDtos.CancelRequest;
import mx.salter.api.preparation.PreparationDtos.ConfirmRequest;
import mx.salter.api.preparation.PreparationDtos.ImportResult;
import mx.salter.api.preparation.PreparationDtos.OrderRequest;
import mx.salter.api.preparation.PreparationDtos.PreparationDto;
import mx.salter.api.preparation.PreparationDtos.PreparationSummary;
import mx.salter.api.preparation.PreparationDtos.RouteRequest;
import mx.salter.api.preparation.PreparationDtos.RowRequest;
import mx.salter.api.preparation.PreparationDtos.SettingsRequest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/preparations")
@Tag(name = "Preparación de manifiestos desde Excel")
public class PreparationController {
    private static final String READ = "hasAnyAuthority('GUIDES_CREATE','MANIFESTS_VIEW','MANIFESTS_MANAGE')";
    private static final String WRITE = "hasAuthority('GUIDES_CREATE')";

    private final PreparationService service;

    public PreparationController(PreparationService service) {
        this.service = service;
    }

    @PostMapping(value = "/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(WRITE)
    @Operation(summary = "Lee el reporte de carga y GUARDA la preparación (una por ruta). Repetir el archivo continúa la que esté abierta.")
    public ImportResult importFile(@RequestPart("file") MultipartFile file, @RequestParam(required = false) Long senderId) {
        try {
            return service.importFile(file, senderId);
        } catch (DataIntegrityViolationException e) {
            // Dos personas subieron el mismo archivo a la vez: la segunda continúa la preparación de la primera.
            return service.importFile(file, senderId);
        }
    }

    @GetMapping
    @PreAuthorize(READ)
    @Operation(summary = "Preparaciones guardadas, con filtros por fecha, ruta, remitente, usuario y estado.")
    public PageResponse<PreparationSummary> search(@RequestParam(required = false) ManifestPreparation.Status status,
                                                   @RequestParam(required = false) Long senderId, @RequestParam(required = false) Long shippingRouteId,
                                                   @RequestParam(required = false) Long userId,
                                                   @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                                   @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                                   @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        return service.search(status, senderId, shippingRouteId, userId, from, to, page, size);
    }

    @GetMapping("/creators")
    @PreAuthorize(READ)
    public List<Ref> creators() {
        return service.creators();
    }

    @GetMapping("/{id}")
    @PreAuthorize(READ)
    public PreparationDto get(@PathVariable Long id) {
        return service.get(id);
    }

    @PutMapping("/{id}")
    @PreAuthorize(WRITE)
    public PreparationDto update(@PathVariable Long id, @Valid @RequestBody SettingsRequest req) {
        return service.updateSettings(id, req);
    }

    @PostMapping("/{id}/rows")
    @PreAuthorize(WRITE)
    @Operation(summary = "Agrega una guía que no venía en el Excel (provisional, sin folio).")
    public PreparationDto addRow(@PathVariable Long id, @Valid @RequestBody RowRequest req) {
        return service.addRow(id, req);
    }

    @PutMapping("/{id}/rows/{rowId}")
    @PreAuthorize(WRITE)
    public PreparationDto updateRow(@PathVariable Long id, @PathVariable Long rowId, @Valid @RequestBody RowRequest req) {
        return service.updateRow(id, rowId, req);
    }

    @DeleteMapping("/{id}/rows/{rowId}")
    @PreAuthorize(WRITE)
    public PreparationDto removeRow(@PathVariable Long id, @PathVariable Long rowId, @RequestParam Long version) {
        return service.removeRow(id, rowId, version);
    }

    @PutMapping("/{id}/order")
    @PreAuthorize(WRITE)
    public PreparationDto reorder(@PathVariable Long id, @Valid @RequestBody OrderRequest req) {
        return service.reorder(id, req);
    }

    @PostMapping("/{id}/route")
    @PreAuthorize(WRITE)
    @Operation(summary = "Cambia la ruta de embarque de la preparación (permiso ROUTES_REASSIGN y motivo).")
    public PreparationDto changeRoute(@PathVariable Long id, @Valid @RequestBody RouteRequest req) {
        return service.changeRoute(id, req);
    }

    @PostMapping("/{id}/rows/{rowId}/route")
    @PreAuthorize(WRITE)
    @Operation(summary = "Pasa una guía propuesta a la preparación de otra ruta del mismo archivo.")
    public PreparationDto changeRowRoute(@PathVariable Long id, @PathVariable Long rowId, @Valid @RequestBody RouteRequest req) {
        return service.changeRowRoute(id, rowId, req);
    }

    @PostMapping("/{id}/confirm")
    @PreAuthorize(WRITE)
    @Operation(summary = "Genera las guías (todas o ninguna) dentro del manifiesto de la ruta. Repetir la solicitud no duplica.")
    public PreparationDto confirm(@PathVariable Long id, @Valid @RequestBody ConfirmRequest req) {
        return service.confirm(id, req);
    }

    @PostMapping("/{id}/cancel")
    @PreAuthorize(WRITE)
    @Operation(summary = "Cancela la preparación. Queda en el historial y no consume folios.")
    public PreparationDto cancel(@PathVariable Long id, @Valid @RequestBody CancelRequest req) {
        return service.cancel(id, req);
    }
}
