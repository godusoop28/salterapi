package mx.salter.api.guide;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.time.LocalDate;
import java.util.List;
import mx.salter.api.common.ApiException;
import mx.salter.api.common.PageResponse;
import mx.salter.api.guide.GuideDtos.CorrectionRequest;
import mx.salter.api.guide.GuideDtos.CreateResult;
import mx.salter.api.guide.GuideDtos.GuideDto;
import mx.salter.api.guide.GuideDtos.GuideFilter;
import mx.salter.api.guide.GuideDtos.GuideRequest;
import mx.salter.api.guide.GuideDtos.GuideSummaryDto;
import mx.salter.api.guide.GuideDtos.MovementDto;
import mx.salter.api.guide.GuideDtos.NoteRequest;
import mx.salter.api.guide.GuideDtos.ReasonRequest;
import mx.salter.api.security.CurrentUser;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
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
@RequestMapping("/api/guides")
@Tag(name = "Guías")
public class GuideController {
    private final GuideService service;
    private final GuidePdfService pdf;
    private final GuideImportService importer;
    private final GuideImportSummaryService importSummary;

    public GuideController(GuideService service, GuidePdfService pdf, GuideImportService importer, GuideImportSummaryService importSummary) {
        this.service = service;
        this.pdf = pdf;
        this.importer = importer;
        this.importSummary = importSummary;
    }

    @GetMapping
    @Operation(summary = "Lista guías dentro del alcance del usuario, con filtros y paginación.")
    public PageResponse<GuideSummaryDto> search(@RequestParam(required = false) String q,
                                                @RequestParam(required = false) List<GuideStatus> status,
                                                @RequestParam(required = false) Long senderId,
                                                @RequestParam(required = false) Long shiftId,
                                                @RequestParam(required = false) Long courierId,
                                                @RequestParam(required = false) Boolean mine,
                                                @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                                @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                                @RequestParam(required = false) Boolean withoutManifest,
                                                @RequestParam(required = false) String folio,
                                                @RequestParam(required = false) String subRoute,
                                                @RequestParam(required = false) Long shippingRouteId,
                                                @RequestParam(required = false) Long manifestId,
                                                @RequestParam(required = false) String client,
                                                @RequestParam(required = false) Integer page,
                                                @RequestParam(required = false) Integer size) {
        return service.search(new GuideFilter(q, status, senderId, shiftId, courierId, mine, from, to, withoutManifest, folio,
                subRoute, shippingRouteId, manifestId, client), page, size);
    }

    public record BarcodeResult(GuideBarcode.Payload payload, Long guideId) {}

    @GetMapping("/barcode")
    @Operation(summary = "Interpreta el contenido leído del código PDF417 (V2 o anterior) y localiza la guía si está en tu alcance. "
            + "El código no contiene datos personales: la información completa se obtiene con /by-folio.")
    public BarcodeResult decodeBarcode(@RequestParam String code) {
        GuideBarcode.Payload payload;
        try {
            payload = GuideBarcode.decode(code);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_BARCODE", "El código leído está vacío o no es de una guía SALTER.");
        }
        Long id;
        try {
            id = service.getByFolio(payload.folio()).id();
        } catch (ApiException e) {
            id = null;
        }
        return new BarcodeResult(payload, id);
    }

    public record ServiceOption(String code, int days) {}

    @GetMapping("/services")
    @Operation(summary = "Tipos de servicio de la guía y días para calcular la fecha compromiso.")
    public List<ServiceOption> services() {
        return service.serviceDays().entrySet().stream().map(e -> new ServiceOption(e.getKey(), e.getValue())).toList();
    }

    @GetMapping("/{id}")
    public GuideDto get(@PathVariable Long id) {
        return service.get(id);
    }

    @GetMapping("/by-folio/{folio}")
    @Operation(summary = "Busca una guía por folio (compatible con lectura futura por QR o código de barras).")
    public GuideDto byFolio(@PathVariable String folio) {
        return service.getByFolio(folio);
    }

    @GetMapping("/locations")
    @PreAuthorize("hasAuthority('ROUTES_REASSIGN')")
    @Operation(summary = "Locales o centros ya usados en traslados y recepciones (sugerencias).")
    public List<String> locations() {
        return service.locations();
    }

    @PostMapping("/{id}/transfer")
    @PreAuthorize("hasAuthority('ROUTES_REASSIGN')")
    @Operation(summary = "Traslada la guía a otro local o centro, con motivo. Queda en su historial.")
    public GuideDto transfer(@PathVariable Long id, @Valid @RequestBody GuideDtos.TransferRequest req) {
        return service.transfer(id, req);
    }

    @GetMapping("/{id}/movements")
    public List<MovementDto> movements(@PathVariable Long id) {
        return service.movements(id);
    }

    @PostMapping
    @PreAuthorize("hasAuthority('GUIDES_CREATE')")
    @Operation(summary = "Elabora una guía (borrador o confirmada). Reenviar el mismo clientRequestId devuelve la guía ya creada.")
    public ResponseEntity<GuideDto> create(@Valid @RequestBody GuideRequest req) {
        CreateResult r;
        try {
            r = service.create(req);
        } catch (DataIntegrityViolationException e) {
            // Dos envíos simultáneos con el mismo clientRequestId: el segundo devuelve la guía del primero.
            if (req.clientRequestId() == null) throw e;
            r = service.create(req);
            if (r.created()) throw ApiException.conflict("DUPLICATE_REQUEST", "La solicitud ya fue procesada.");
        }
        return ResponseEntity.status(r.created() ? HttpStatus.CREATED : HttpStatus.OK).body(r.guide());
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('GUIDES_CREATE')")
    @Operation(summary = "Actualiza un borrador.")
    public GuideDto update(@PathVariable Long id, @Valid @RequestBody GuideRequest req) {
        return service.updateDraft(id, req);
    }

    @PostMapping(value = "/import/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAuthority('GUIDES_CREATE')")
    @Operation(summary = "Lee el reporte de carga (Excel) y propone una guía por cliente, con sus pedidos y bultos.")
    public GuideImportService.ImportPreview importPreview(@RequestPart("file") MultipartFile file,
                                                          @RequestParam(required = false) Long senderId) {
        return importer.preview(file, senderId);
    }

    @PostMapping("/import/commit")
    @PreAuthorize("hasAuthority('GUIDES_CREATE')")
    @Operation(summary = "Genera las guías de la previsualización revisada. Una transacción por guía; reintentar con el mismo "
            + "archivo no duplica. Devuelve qué se creó, omitió o rechazó.")
    public GuideImportService.CommitResult importCommit(@Valid @RequestBody GuideImportService.CommitRequest req) {
        if (req.confirm()) CurrentUser.require(mx.salter.api.security.Permission.GUIDES_CONFIRM);
        return importer.commit(req);
    }

    @PostMapping("/import/batches/{batchId}/discard")
    @PreAuthorize("hasAuthority('GUIDES_CREATE')")
    @Operation(summary = "Cancela la importación: sus guías provisionales (sin folio) salen del manifiesto. El consecutivo no se pierde.")
    public GuideImportService.DiscardResult importDiscard(@PathVariable Long batchId) {
        return importer.discard(batchId);
    }

    @PostMapping("/import/summary")
    @PreAuthorize("hasAuthority('GUIDES_CREATE')")
    @Operation(summary = "Resumen (PDF o Excel) de las guías estimadas de la importación revisada, ANTES de confirmarlas. No guarda nada.")
    public ResponseEntity<byte[]> importSummary(@Valid @RequestBody GuideImportSummaryService.SummaryRequest req,
                                                @RequestParam(required = false, defaultValue = "PDF") GuideImportSummaryService.Format format) {
        GuideImportSummaryService.Rendered r = importSummary.render(req, format);
        MediaType type = format == GuideImportSummaryService.Format.XLSX
                ? MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
                : MediaType.APPLICATION_PDF;
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(r.filename()).build().toString())
                .contentType(type)
                .body(r.bytes());
    }

    @PostMapping("/{id}/route")
    @PreAuthorize("hasAuthority('ROUTES_REASSIGN')")
    @Operation(summary = "Cambia la ruta de embarque de la guía (motivo obligatorio; queda en el historial y en el manifiesto).")
    public GuideDto changeRoute(@PathVariable Long id, @Valid @RequestBody mx.salter.api.route.RouteDtos.RouteChangeRequest req) {
        return service.changeRoute(id, req);
    }

    @PostMapping("/{id}/confirm")
    @PreAuthorize("hasAuthority('GUIDES_CONFIRM')")
    @Operation(summary = "Confirma un borrador y asigna el folio único.")
    public GuideDto confirm(@PathVariable Long id, @RequestParam(required = false) Long version) {
        return service.confirm(id, version);
    }

    @PostMapping("/{id}/cancel")
    public GuideDto cancel(@PathVariable Long id, @Valid @RequestBody ReasonRequest req) {
        return service.cancel(id, req.reason());
    }

    @PostMapping("/{id}/corrections")
    @PreAuthorize("hasAuthority('GUIDES_CORRECT')")
    @Operation(summary = "Corrección auditada de una guía confirmada. SÓLO el Administrador (se valida rol y permiso en el servicio).")
    public GuideDto correct(@PathVariable Long id, @Valid @RequestBody CorrectionRequest req) {
        return service.correct(id, req);
    }

    @PostMapping("/{id}/hold")
    @PreAuthorize("hasAuthority('GUIDES_HOLD')")
    public GuideDto hold(@PathVariable Long id, @Valid @RequestBody ReasonRequest req) {
        return service.hold(id, req.reason());
    }

    @PostMapping("/{id}/release")
    @PreAuthorize("hasAuthority('GUIDES_HOLD')")
    public GuideDto release(@PathVariable Long id, @RequestBody(required = false) NoteRequest req) {
        return service.release(id, req == null ? null : req.notes());
    }

    @PostMapping("/{id}/notes")
    @Operation(summary = "Registra una observación en el historial sin cambiar el estado.")
    public GuideDto addNote(@PathVariable Long id, @Valid @RequestBody NoteRequest req) {
        return service.addNote(id, req.notes(), req.location());
    }

    @GetMapping("/{id}/pdf")
    @Operation(summary = "Documento de guía (formato del cliente). variant=CLIENTE (formato oficial con consignatario, por defecto) o "
            + "INTERNA (agrega el teléfono; personal operativo); size=LETTER o LABEL_4X6.")
    public ResponseEntity<byte[]> pdf(@PathVariable Long id,
                                      @RequestParam(required = false, defaultValue = "CLIENTE") GuidePdfService.Variant variant,
                                      @RequestParam(required = false) String size) {
        GuidePdfService.Rendered r = pdf.render(id, CurrentUser.get(), variant, size);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline().filename(r.filename()).build().toString())
                .contentType(MediaType.APPLICATION_PDF)
                .body(r.bytes());
    }
}
