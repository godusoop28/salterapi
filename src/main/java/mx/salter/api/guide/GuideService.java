package mx.salter.api.guide;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import mx.salter.api.audit.AuditService;
import mx.salter.api.auth.AuthDtos.Ref;
import mx.salter.api.catalog.ConceptRepository;
import mx.salter.api.catalog.FolioService;
import mx.salter.api.catalog.MerchandiseConcept;
import mx.salter.api.catalog.SettingsService;
import mx.salter.api.catalog.Shift;
import mx.salter.api.catalog.ShiftRepository;
import mx.salter.api.common.Address;
import mx.salter.api.common.AddressDto;
import mx.salter.api.common.ApiException;
import mx.salter.api.common.PageResponse;
import mx.salter.api.common.Paging;
import mx.salter.api.common.Text;
import mx.salter.api.guide.GuideDtos.AssignmentDto;
import mx.salter.api.guide.GuideDtos.CorrectionRequest;
import mx.salter.api.guide.GuideDtos.CreateResult;
import mx.salter.api.guide.GuideDtos.DeliveryDto;
import mx.salter.api.guide.GuideDtos.GuideDto;
import mx.salter.api.guide.GuideDtos.GuideFilter;
import mx.salter.api.guide.GuideDtos.GuideRequest;
import mx.salter.api.guide.GuideDtos.GuideSummaryDto;
import mx.salter.api.guide.GuideDtos.ItemDto;
import mx.salter.api.guide.GuideDtos.ItemInput;
import mx.salter.api.guide.GuideDtos.ManifestRef;
import mx.salter.api.guide.GuideDtos.MovementDto;
import mx.salter.api.guide.GuideDtos.NewRecipientInput;
import mx.salter.api.guide.GuideDtos.PartyDto;
import mx.salter.api.guide.GuideDtos.ReceptionDto;
import mx.salter.api.guide.GuideDtos.ShippingDto;
import mx.salter.api.guide.GuideDtos.ShippingInput;
import mx.salter.api.sender.GuidePrefix;
import mx.salter.api.incident.IncidentRepository;
import mx.salter.api.manifest.ManifestGuideRepository;
import mx.salter.api.operation.AssignmentRepository;
import mx.salter.api.operation.DeliveryRepository;
import mx.salter.api.operation.ReceptionRepository;
import mx.salter.api.recipient.Recipient;
import mx.salter.api.recipient.RecipientDtos.RecipientDto;
import mx.salter.api.recipient.RecipientDtos.RecipientRequest;
import mx.salter.api.recipient.RecipientRepository;
import mx.salter.api.recipient.RecipientService;
import mx.salter.api.security.CurrentUser;
import mx.salter.api.security.Permission;
import mx.salter.api.security.SalterPrincipal;
import mx.salter.api.sender.Sender;
import mx.salter.api.sender.SenderService;
import mx.salter.api.user.User;
import mx.salter.api.user.UserRepository;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class GuideService {
    private final GuideRepository guides;
    private final GuideMovementRepository movements;
    private final GuideStateMachine fsm;
    private final GuideAccess access;
    private final FolioService folios;
    private final SenderService senders;
    private final RecipientService recipientService;
    private final RecipientRepository recipients;
    private final ShiftRepository shifts;
    private final ConceptRepository concepts;
    private final UserRepository users;
    private final ManifestGuideRepository manifestGuides;
    private final AssignmentRepository assignments;
    private final ReceptionRepository receptions;
    private final DeliveryRepository deliveries;
    private final IncidentRepository incidents;
    private final SettingsService settings;
    private final AuditService audit;
    private final mx.salter.api.manifest.ManifestPlanner planner;
    private final mx.salter.api.route.RouteService routeService;
    private final GuidePackageRepository packages;
    private final Clock clock;
    private final ZoneId zone;

    public GuideService(GuideRepository guides, GuideMovementRepository movements, GuideStateMachine fsm, GuideAccess access,
                        FolioService folios, SenderService senders, RecipientService recipientService, RecipientRepository recipients,
                        ShiftRepository shifts, ConceptRepository concepts, UserRepository users,
                        ManifestGuideRepository manifestGuides, AssignmentRepository assignments, ReceptionRepository receptions,
                        DeliveryRepository deliveries, IncidentRepository incidents, SettingsService settings, AuditService audit,
                        mx.salter.api.manifest.ManifestPlanner planner, mx.salter.api.route.RouteService routeService,
                        GuidePackageRepository packages, Clock clock, ZoneId zone) {
        this.guides = guides;
        this.movements = movements;
        this.fsm = fsm;
        this.access = access;
        this.folios = folios;
        this.senders = senders;
        this.recipientService = recipientService;
        this.recipients = recipients;
        this.shifts = shifts;
        this.concepts = concepts;
        this.users = users;
        this.manifestGuides = manifestGuides;
        this.assignments = assignments;
        this.receptions = receptions;
        this.deliveries = deliveries;
        this.incidents = incidents;
        this.settings = settings;
        this.audit = audit;
        this.planner = planner;
        this.routeService = routeService;
        this.packages = packages;
        this.clock = clock;
        this.zone = zone;
    }

    // ───────────────────────── Consulta ─────────────────────────

    @Transactional(readOnly = true)
    public PageResponse<GuideSummaryDto> search(GuideFilter f, Integer page, Integer size) {
        SalterPrincipal p = CurrentUser.get();
        var spec = access.scope(p).and(GuideSpecs.filter(f, zone, p));
        return PageResponse.of(guides.findAll(spec, Paging.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt", "id"))),
                GuideService::toSummary);
    }

    @Transactional(readOnly = true)
    public GuideDto get(Long id) {
        Guide g = guides.findDetailed(id).orElseThrow(() -> ApiException.notFound("Guía"));
        access.requireView(CurrentUser.get(), g);
        return toDto(g);
    }

    @Transactional(readOnly = true)
    public GuideDto getByFolio(String folio) {
        Guide g = guides.findByFolioIgnoreCase(normalizeFolio(folio)).orElseThrow(() -> ApiException.notFound("Guía"));
        access.requireView(CurrentUser.get(), g);
        return toDto(g);
    }

    /**
     * Normaliza un folio capturado o leído con escáner: el código PDF417 de la guía trae "FOLIO|ORIGEN|DESTINO|…"
     * y en el documento se imprime con espacio ("ATM 000000001").
     */
    public static String normalizeFolio(String raw) {
        if (raw == null) return "";
        String f = raw.trim();
        int bar = f.indexOf('|');
        if (bar >= 0) f = f.substring(0, bar);
        f = f.replaceAll("\\s+", "").toUpperCase();
        // ATM-000000001 → ATM000000001 (sólo en el formato de siglas + número largo)
        if (f.matches("^[A-Z]{2,6}-\\d{7,}$")) f = f.replace("-", "");
        return f;
    }

    @Transactional(readOnly = true)
    public List<String> locations() {
        return guides.findLocations();
    }

    /** Guía visible para el usuario actual, con bloqueo de escritura para operar sobre ella. */
    @Transactional
    public Guide lockAccessible(Long id) {
        Guide g = guides.lockById(id).orElseThrow(() -> ApiException.notFound("Guía"));
        access.requireView(CurrentUser.get(), g);
        return g;
    }

    @Transactional(readOnly = true)
    public List<MovementDto> movements(Long id) {
        Guide g = guides.findById(id).orElseThrow(() -> ApiException.notFound("Guía"));
        access.requireView(CurrentUser.get(), g);
        return movements.findByGuideIdOrderByOccurredAtAscIdAsc(id).stream().map(MovementDto::of).toList();
    }

    // ───────────────────────── Elaboración ─────────────────────────

    @Transactional
    public CreateResult create(GuideRequest req) {
        return create(req, false);
    }

    /** {@code routeAuthorized}: la ruta distinta de la predeterminada ya la autorizó y registró quien tenía permiso. */
    @Transactional
    public CreateResult create(GuideRequest req, boolean routeAuthorized) {
        SalterPrincipal p = CurrentUser.get();
        if (req.clientRequestId() != null) {
            var existing = guides.findByCreatedByIdAndClientRequestId(p.userId(), req.clientRequestId());
            if (existing.isPresent()) return new CreateResult(toDto(existing.get()), false);
        }
        if (req.confirm() && !p.has(Permission.GUIDES_CONFIRM)) {
            throw ApiException.forbidden("No tienes permiso para confirmar guías. Guárdala como borrador.");
        }
        Sender s = senders.requireAccessible(req.senderId());
        if (!req.allowDuplicateOrder()) rejectDuplicateOrders(s.getId(), req.orderReference(), null);
        User creator = users.getReferenceById(p.userId());
        Guide g = new Guide();
        g.setClientRequestId(req.clientRequestId());
        g.setCreatedBy(creator);
        g.setSender(s);
        snapshotSender(g, s);
        g.setShift(resolveShift(req.shiftId()));
        applyRecipient(g, s, req.recipientId(), req.newRecipient());
        applyDetails(g, req.cdReference(), req.orderReference(), req.subRoute(), req.packageCount(), req.items(), req.notes(),
                req.shipping() != null && Boolean.TRUE.equals(req.shipping().weightNotApplicable()));
        applyShipping(g, s, req.shipping(), false);
        applyRecipientDefaults(g);
        mx.salter.api.manifest.Manifest target = null;
        if (req.manifestId() != null) {
            // Guía extemporánea agregada a mano al manifiesto en preparación: toma la ruta del manifiesto.
            CurrentUser.require(Permission.MANIFESTS_MANAGE);
            target = planner.lockOpen(req.manifestId());
            if (target.getSender() != null && !target.getSender().getId().equals(s.getId())) {
                throw ApiException.business("OTHER_SENDER", "El manifiesto " + target.getNumber() + " es del remitente " + target.getSender().getName() + ".");
            }
        }
        Map<String, Object> routeChange = null;
        if (target != null && target.getShippingRoute() != null) g.setShippingRoute(target.getShippingRoute());
        else routeChange = applyRoute(g, s, req.shippingRouteId(), req.routeChangeReason(), routeAuthorized);
        guides.saveAndFlush(g);
        fsm.record(g, MovementType.CREACION, null, null, null);
        if (routeChange != null) fsm.record(g, MovementType.CAMBIO_RUTA, req.routeChangeReason(), null, routeChange);
        audit.record("GUIDE_CREATED", "GUIDE", g.getId(), Map.of("senderId", s.getId(), "oneTimeRecipient", g.isRcptOneTime()));
        if (target != null) makeProvisional(g, target);
        else if (req.confirm()) doConfirm(g);
        return new CreateResult(toDto(g), true);
    }

    @Transactional
    public GuideDto updateDraft(Long id, GuideRequest req) {
        SalterPrincipal p = CurrentUser.get();
        Guide g = lockAccessible(id);
        if (g.getStatus() != GuideStatus.BORRADOR) {
            throw ApiException.business("NOT_DRAFT", "Sólo se pueden editar guías en borrador. Para guías confirmadas solicita una corrección.");
        }
        if (!g.getCreatedBy().getId().equals(p.userId()) && !p.has(Permission.GUIDES_VIEW_ALL)) {
            throw ApiException.forbidden("Sólo puedes editar tus propios borradores.");
        }
        checkVersion(g, req.version());
        if (req.confirm() && !p.has(Permission.GUIDES_CONFIRM)) {
            throw ApiException.forbidden("No tienes permiso para confirmar guías.");
        }
        var provisionalIn = manifestGuides.findByGuideIdAndActiveTrue(g.getId()).map(mg -> mg.getManifest()).orElse(null);
        if (req.confirm() && provisionalIn != null) throw provisionalError(provisionalIn);
        if (!req.allowDuplicateOrder()) rejectDuplicateOrders(g.getSender().getId(), req.orderReference(), g.getId());
        Sender s = req.senderId() == null || req.senderId().equals(g.getSender().getId())
                ? g.getSender() : senders.requireAccessible(req.senderId());
        g.setSender(s);
        snapshotSender(g, s);
        if (req.shiftId() != null) g.setShift(resolveShift(req.shiftId()));
        applyRecipient(g, s, req.recipientId(), req.newRecipient());
        applyDetails(g, req.cdReference(), req.orderReference(), req.subRoute(), req.packageCount(), req.items(), req.notes(),
                req.shipping() != null && Boolean.TRUE.equals(req.shipping().weightNotApplicable()));
        applyShipping(g, s, req.shipping(), false);
        applyRecipientDefaults(g);
        Long previousRoute = g.getShippingRoute() == null ? null : g.getShippingRoute().getId();
        // Provisional: sigue en su manifiesto (y en su ruta) hasta que se cierre.
        Map<String, Object> routeChange = provisionalIn != null ? null : applyRoute(g, s, req.shippingRouteId(), req.routeChangeReason(), false);
        if (provisionalIn != null) validateForConfirmation(g);
        fsm.record(g, MovementType.EDICION, null, null, null);
        if (routeChange != null && !Objects.equals(previousRoute, g.getShippingRoute() == null ? null : g.getShippingRoute().getId())) {
            fsm.record(g, MovementType.CAMBIO_RUTA, req.routeChangeReason(), null, routeChange);
        }
        if (req.confirm()) doConfirm(g);
        guides.flush();
        return toDto(g);
    }

    @Transactional
    public GuideDto confirm(Long id, Long version) {
        SalterPrincipal p = CurrentUser.get();
        CurrentUser.require(Permission.GUIDES_CONFIRM);
        Guide g = lockAccessible(id);
        checkVersion(g, version);
        if (g.getStatus() == GuideStatus.CONFIRMADA) {
            throw ApiException.conflict("ALREADY_CONFIRMED", "La guía ya fue confirmada con el folio " + g.getFolio() + ".");
        }
        if (!p.has(Permission.GUIDES_VIEW_ALL) && !g.getCreatedBy().getId().equals(p.userId())) {
            throw ApiException.forbidden("Sólo puedes confirmar tus propias guías.");
        }
        var provisionalIn = manifestGuides.findByGuideIdAndActiveTrue(g.getId()).map(mg -> mg.getManifest()).orElse(null);
        if (provisionalIn != null) throw provisionalError(provisionalIn);
        doConfirm(g);
        guides.flush();
        return toDto(g);
    }

    private void doConfirm(Guide g) {
        assignFolio(g);
        // Se incorpora al manifiesto EN PREPARACIÓN de su ruta de embarque (no lo cierra ni lo despacha).
        planner.attach(g);
    }

    private static ApiException provisionalError(mx.salter.api.manifest.Manifest m) {
        return ApiException.business("PROVISIONAL_GUIDE", "La guía es provisional del manifiesto " + m.getNumber()
                + ": recibe su folio al cerrar (confirmar) el manifiesto, en el consecutivo del manifiesto.");
    }

    /**
     * Guía PROVISIONAL: borrador sin folio dentro del manifiesto en preparación ({@code target}, o el de su ruta).
     * Se valida desde ahora que tenga lo necesario para confirmarse, para que el cierre del manifiesto no falle.
     *
     * @return el manifiesto, o vacío si la guía no tiene ruta de embarque (queda como borrador normal)
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public java.util.Optional<mx.salter.api.manifest.Manifest> makeProvisional(Guide g, mx.salter.api.manifest.Manifest target) {
        if (g.getStatus() != GuideStatus.BORRADOR) throw ApiException.business("NOT_DRAFT", "Sólo un borrador puede ser provisional.");
        validateForConfirmation(g);
        return planner.attachProvisional(g, target);
    }

    /** Cierre del manifiesto: la guía provisional toma su folio (ya está en el manifiesto; no se vuelve a agrupar). */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void confirmFromManifest(Guide g) {
        try {
            assignFolio(g);
        } catch (ApiException e) {
            throw ApiException.business(e.getCode(), "Guía " + g.displayReference() + " (" + g.getRcptName() + "): " + e.getMessage());
        }
    }

    /**
     * Descarta una guía provisional (cancelar la importación o el manifiesto): se retira del manifiesto y se cancela.
     * Nunca tuvo folio, así que el consecutivo no se pierde: lo toma la siguiente guía. Se libera su identificador de
     * solicitud para que el mismo archivo pueda volver a importarse.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void discardProvisional(Guide g, String reason) {
        if (g.getStatus() != GuideStatus.BORRADOR) return;
        planner.detach(g, reason);
        cancelDraft(g, reason, CurrentUser.get().userId());
    }

    private void cancelDraft(Guide g, String reason, Long userId) {
        fsm.transition(g, GuideStatus.CANCELADA, MovementType.CANCELACION, reason, null, null);
        g.setCancelledAt(clock.instant());
        g.setCancelledBy(users.getReferenceById(userId));
        g.setCancelReason(reason.trim());
        g.setClientRequestId(null);
        audit.record("GUIDE_CANCELLED", "GUIDE", g.getId(), Map.of("from", GuideStatus.BORRADOR.name(), "reason", reason.trim()));
        guides.flush();
    }

    /** Folios estimados de guías provisionales, en el orden dado (siguiente número de cada juego de siglas). */
    @Transactional(readOnly = true)
    public Map<Long, String> estimateFolios(List<Guide> provisionalInOrder) {
        int padding = folioDigits();
        Map<String, Long> next = new java.util.HashMap<>();
        Map<Long, String> out = new LinkedHashMap<>();
        for (Guide g : provisionalInOrder) {
            String prefix = GuidePrefix.of(g.getSender());
            long v = next.computeIfAbsent(prefix, folios::peekGuide);
            out.put(g.getId(), FolioService.formatGuide(prefix, v, padding));
            next.put(prefix, v + 1);
        }
        return out;
    }

    private void assignFolio(Guide g) {
        validateForConfirmation(g);
        if (!g.getStatus().canTransitionTo(GuideStatus.CONFIRMADA)) {
            throw ApiException.business("INVALID_TRANSITION", "La guía no se puede confirmar en su estado actual.");
        }
        // El folio se toma en la misma transacción: si algo falla después, se revierte y el número no se consume.
        int padding = folioDigits();
        String folio = folios.nextGuide(GuidePrefix.of(g.getSender()), padding);
        fsm.transition(g, GuideStatus.CONFIRMADA, MovementType.CONFIRMACION, null, null, null);
        g.setFolio(folio);
        g.setConfirmedAt(clock.instant());
        if (g.getCommitmentDate() == null) {
            g.setCommitmentDate(LocalDate.now(clock.withZone(zone)).plusDays(serviceDays().getOrDefault(g.getServiceType(), 1)));
        }
        g.setConfirmedBy(users.getReferenceById(CurrentUser.get().userId()));
        audit.record("GUIDE_CONFIRMED", "GUIDE", g.getId(), Map.of("folio", g.getFolio()));
        guides.flush();
    }

    @Transactional
    public GuideDto cancel(Long id, String reason) {
        SalterPrincipal p = CurrentUser.get();
        Guide g = lockAccessible(id);
        boolean ownDraft = g.getStatus() == GuideStatus.BORRADOR && g.getCreatedBy().getId().equals(p.userId());
        if (!ownDraft && !p.has(Permission.GUIDES_CANCEL)) {
            throw ApiException.forbidden("No tienes permiso para cancelar esta guía.");
        }
        var inManifest = manifestGuides.findByGuideIdAndActiveTrue(g.getId());
        if (inManifest.isPresent() && g.getStatus() == GuideStatus.BORRADOR
                && inManifest.get().getManifest().getStatus() == mx.salter.api.manifest.Manifest.Status.BORRADOR) {
            // Provisional: se retira del manifiesto en preparación y se cancela (no tenía folio).
            planner.detach(g, reason);
            cancelDraft(g, reason, p.userId());
            return toDto(g);
        }
        inManifest.ifPresent(mg -> {
            throw ApiException.business("IN_MANIFEST", "La guía pertenece al manifiesto " + mg.getManifest().getNumber()
                    + ". Retírala del manifiesto antes de cancelarla.");
        });
        GuideStatus from = g.getStatus();
        fsm.transition(g, GuideStatus.CANCELADA, MovementType.CANCELACION, reason, null, null);
        g.setCancelledAt(clock.instant());
        g.setCancelledBy(users.getReferenceById(p.userId()));
        g.setCancelReason(reason.trim());
        assignments.findByGuideIdAndActiveTrue(g.getId()).ifPresent(a -> {
            a.setActive(false);
            a.setReleasedAt(clock.instant());
            a.setReleasedBy(p.userId());
        });
        audit.record("GUIDE_CANCELLED", "GUIDE", g.getId(), Map.of("from", from.name(), "reason", reason.trim()));
        guides.flush();
        return toDto(g);
    }

    /**
     * Corrección auditada de una guía confirmada que aún no está en un manifiesto cerrado.
     * Se registra el valor anterior y el nuevo en el historial; el folio no cambia.
     */
    @Transactional
    public GuideDto correct(Long id, CorrectionRequest req) {
        requireAdminCorrection(CurrentUser.get());
        Guide g = lockAccessible(id);
        checkVersion(g, req.version());
        if (g.getStatus() != GuideStatus.CONFIRMADA) {
            throw ApiException.business("NOT_CORRECTABLE", "Sólo se pueden corregir guías confirmadas que aún no están listas para salida.");
        }
        Map<String, Object> before = snapshotForAudit(g);
        if (req.recipient() != null) {
            NewRecipientInput r = req.recipient();
            g.setRcptName(Text.join(r.firstName(), r.lastName()));
            g.setRcptPhone(Text.trimToNull(r.phone()));
            g.setRcptEmail(Text.trimToNull(r.email()));
            applyRcptAddress(g, r.address() == null ? new Address() : r.address().toEntity());
        }
        applyDetails(g,
                req.cdReference() != null ? req.cdReference() : g.getCdReference(),
                req.orderReference() != null ? req.orderReference() : g.getOrderReference(),
                req.subRoute() != null ? req.subRoute() : g.getSubRoute(),
                req.packageCount(),
                req.items() != null && !req.items().isEmpty() ? req.items() : null,
                req.notes() != null ? req.notes() : g.getNotes(),
                req.shipping() != null && req.shipping().weightNotApplicable() != null ? req.shipping().weightNotApplicable() : g.isWeightNotApplicable());
        if (req.shipping() != null) applyShipping(g, g.getSender(), req.shipping(), true);
        if (g.getPackageCount() == null || g.getPackageCount() <= 0) {
            throw ApiException.business("INVALID_PIECES", "La guía confirmada debe conservar al menos una pieza.");
        }
        Map<String, Object> after = snapshotForAudit(g);
        Map<String, Object> diff = new LinkedHashMap<>();
        for (String k : after.keySet()) {
            if (!Objects.equals(before.get(k), after.get(k))) diff.put(k, Map.of("antes", String.valueOf(before.get(k)), "despues", String.valueOf(after.get(k))));
        }
        if (diff.isEmpty()) throw ApiException.business("NO_CHANGES", "La corrección no contiene cambios.");
        fsm.record(g, MovementType.CORRECCION, req.reason(), null, diff);
        audit.record("GUIDE_CORRECTED", "GUIDE", g.getId(), Map.of("reason", req.reason(), "changes", diff));
        guides.flush();
        return toDto(g);
    }

    /**
     * Regla del cliente: después de confirmada, SÓLO el Administrador corrige una guía. No basta el permiso
     * GUIDES_CORRECT concedido a otro rol: se exige además el rol ADMIN.
     */
    static void requireAdminCorrection(SalterPrincipal p) {
        if (!"ADMIN".equals(p.roleCode()) || !p.has(Permission.GUIDES_CORRECT)) {
            throw ApiException.forbidden("Sólo el administrador puede corregir guías confirmadas.");
        }
    }

    /**
     * Cambio de ruta de embarque de una guía: requiere ROUTES_REASSIGN y motivo. Si la guía está en un manifiesto
     * en preparación, se mueve al de la nueva ruta; si su manifiesto ya se cerró o salió, se rechaza.
     * Queda en el historial (ruta anterior, nueva, quién, cuándo y motivo).
     */
    @Transactional
    public GuideDto changeRoute(Long id, mx.salter.api.route.RouteDtos.RouteChangeRequest req) {
        SalterPrincipal p = CurrentUser.get();
        if (!p.has(Permission.ROUTES_REASSIGN)) throw ApiException.forbidden("No tienes permiso para cambiar guías de ruta.");
        Guide g = lockAccessible(id);
        checkVersion(g, req.version());
        if (g.getStatus() != GuideStatus.BORRADOR && g.getStatus() != GuideStatus.CONFIRMADA && g.getStatus() != GuideStatus.RETENIDA) {
            throw ApiException.business("ROUTE_LOCKED", "La guía está «" + g.getStatus().getLabel() + "»: ya no se puede cambiar de ruta.");
        }
        mx.salter.api.route.ShippingRoute to = routeService.requireActive(req.shippingRouteId());
        mx.salter.api.route.ShippingRoute from = g.getShippingRoute();
        if (from != null && from.getId().equals(to.getId())) throw ApiException.business("NO_CHANGES", "La guía ya está en la ruta " + to.getCode() + ".");
        String oldManifest = planner.detach(g, req.reason());
        g.setShippingRoute(to);
        guides.flush();
        Map<String, Object> meta = routeMeta(from, to, req.reason());
        if (oldManifest != null) meta.put("manifiestoAnterior", oldManifest);
        if (g.getStatus() == GuideStatus.CONFIRMADA) {
            planner.attach(g).ifPresent(m -> meta.put("manifiestoNuevo", m.getNumber()));
        } else if (g.getStatus() == GuideStatus.BORRADOR && oldManifest != null) {
            planner.attachProvisional(g, null).ifPresent(m -> meta.put("manifiestoNuevo", m.getNumber()));
        }
        fsm.record(g, MovementType.CAMBIO_RUTA, req.reason(), null, meta);
        audit.record("GUIDE_ROUTE_CHANGED", "GUIDE", g.getId(), meta);
        guides.flush();
        return toDto(g);
    }

    /** Traslado entre locales o centros: queda dónde estaba, a dónde va, quién, cuándo y por qué. */
    @Transactional
    public GuideDto transfer(Long id, GuideDtos.TransferRequest req) {
        CurrentUser.require(Permission.ROUTES_REASSIGN);
        Guide g = lockAccessible(id);
        checkVersion(g, req.version());
        if (g.getStatus() == GuideStatus.BORRADOR || g.getStatus().isTerminal()) {
            throw ApiException.business("NOT_TRANSFERABLE", "La guía está «" + g.getStatus().getLabel() + "»: no se puede trasladar.");
        }
        String from = g.getCurrentLocation(), to = req.location().trim();
        if (to.equalsIgnoreCase(from)) throw ApiException.business("NO_CHANGES", "La guía ya está en " + from + ".");
        g.setCurrentLocation(to);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("localAnterior", from == null ? "Sin registrar" : from);
        meta.put("localNuevo", to);
        fsm.record(g, MovementType.TRASLADO, req.reason(), to, meta);
        audit.record("GUIDE_TRANSFERRED", "GUIDE", g.getId(), meta);
        guides.flush();
        return toDto(g);
    }

    private static Map<String, Object> routeMeta(mx.salter.api.route.ShippingRoute from, mx.salter.api.route.ShippingRoute to, String reason) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("rutaAnterior", from == null ? "Sin ruta" : from.label());
        meta.put("rutaNueva", to == null ? "Sin ruta" : to.label());
        if (reason != null && !reason.isBlank()) meta.put("motivo", reason.trim());
        return meta;
    }

    /**
     * Ruta de embarque de la guía: la predeterminada del remitente o la elegida. Elegir una distinta de la
     * predeterminada es un CAMBIO DE RUTA: exige ROUTES_REASSIGN y motivo.
     *
     * @return metadatos del cambio para el historial, o null si se usó la ruta predeterminada
     */
    private Map<String, Object> applyRoute(Guide g, Sender s, Long requestedId, String reason, boolean authorized) {
        mx.salter.api.route.ShippingRoute def = s.getDefaultShippingRoute();
        if (requestedId == null) {
            // Sin ruta predeterminada: la de la RUTA del destinatario (ej. 74), si está dada de alta.
            if (def == null && g.getRecipient() != null) {
                def = routeService.findActiveByClientRoute(g.getRecipient().getRoute()).orElse(null);
            }
            g.setShippingRoute(def);
            return null;
        }
        mx.salter.api.route.ShippingRoute chosen = routeService.requireActive(requestedId);
        g.setShippingRoute(chosen);
        if (def == null || def.getId().equals(chosen.getId())) return null;
        if (!authorized && !CurrentUser.get().has(Permission.ROUTES_REASSIGN)) {
            throw ApiException.forbidden("No tienes autorización para cambiar la ruta de embarque predeterminada (" + def.getCode() + ").");
        }
        if (reason == null || reason.isBlank()) {
            throw ApiException.badRequest("ROUTE_REASON_REQUIRED", "Indica el motivo del cambio de ruta de embarque.");
        }
        return routeMeta(def, chosen, reason);
    }

    @Transactional
    public GuideDto hold(Long id, String reason) {
        CurrentUser.require(Permission.GUIDES_HOLD);
        Guide g = lockAccessible(id);
        GuideStatus from = g.getStatus();
        fsm.transition(g, GuideStatus.RETENIDA, MovementType.RETENCION, reason, null, null);
        g.setStatusBeforeHold(from);
        audit.record("GUIDE_HELD", "GUIDE", g.getId(), Map.of("from", from.name(), "reason", reason));
        guides.flush();
        return toDto(g);
    }

    @Transactional
    public GuideDto release(Long id, String notes) {
        CurrentUser.require(Permission.GUIDES_HOLD);
        Guide g = lockAccessible(id);
        if (g.getStatus() != GuideStatus.RETENIDA) throw ApiException.business("NOT_HELD", "La guía no está retenida.");
        GuideStatus back = g.getStatusBeforeHold() == null ? GuideStatus.CONFIRMADA : g.getStatusBeforeHold();
        fsm.transition(g, back, MovementType.LIBERACION, notes, null, null);
        g.setStatusBeforeHold(null);
        audit.record("GUIDE_RELEASED", "GUIDE", g.getId(), Map.of("to", back.name()));
        guides.flush();
        return toDto(g);
    }

    @Transactional
    public GuideDto addNote(Long id, String notes, String location) {
        SalterPrincipal p = CurrentUser.get();
        Guide g = lockAccessible(id);
        boolean allowed = p.hasAny(Permission.GUIDES_VIEW_ALL, Permission.DELIVERIES_ANY, Permission.RECEPTION_CONFIRM)
                || access.isAssignedCourier(p, g)
                || (p.has(Permission.GUIDES_VIEW_OWN) && g.getCreatedBy().getId().equals(p.userId()));
        if (!allowed || g.getStatus().isTerminal()) {
            throw ApiException.forbidden("No puedes registrar observaciones en esta guía.");
        }
        fsm.record(g, MovementType.NOTA, notes, location, null);
        return toDto(g);
    }

    // ───────────────────────── Reglas internas ─────────────────────────

    private void checkVersion(Guide g, Long version) {
        if (version != null && version != g.getVersion()) {
            throw ApiException.conflict("CONCURRENT_MODIFICATION", "La guía fue modificada por otra persona. Recarga la información.");
        }
    }

    private Shift resolveShift(Long shiftId) {
        if (shiftId != null) {
            Shift s = shifts.findById(shiftId).orElseThrow(() -> ApiException.badRequest("INVALID_SHIFT", "Turno no válido."));
            if (!s.isActive()) throw ApiException.badRequest("INVALID_SHIFT", "El turno está inactivo.");
            return s;
        }
        LocalTime now = LocalTime.now(clock.withZone(zone));
        return shifts.findAllByOrderByStartTimeAsc().stream().filter(s -> s.isActive() && s.contains(now)).findFirst().orElse(null);
    }

    private static void snapshotSender(Guide g, Sender s) {
        g.setSenderName(s.getName());
        g.setSenderContact(s.getContactName());
        g.setSenderPhone(s.getPhone());
        Address a = s.getAddress() == null ? new Address() : s.getAddress();
        g.setSenderStreet(a.getStreet());
        g.setSenderNeighborhood(a.getNeighborhood());
        g.setSenderCity(a.getCity());
        g.setSenderState(a.getState());
        g.setSenderZip(a.getZip());
    }

    private void applyRecipient(Guide g, Sender s, Long recipientId, NewRecipientInput nr) {
        if (recipientId != null && nr != null) {
            throw ApiException.badRequest("RECIPIENT_AMBIGUOUS", "Selecciona un destinatario existente o captura uno nuevo, no ambos.");
        }
        if (recipientId != null) {
            Recipient r = recipientService.requireAccessible(recipientId);
            if (!r.getSender().getId().equals(s.getId())) {
                throw ApiException.business("RECIPIENT_SENDER_MISMATCH", "El destinatario no pertenece al remitente de la guía.");
            }
            if (!r.isActive()) throw ApiException.business("RECIPIENT_INACTIVE", "El destinatario está dado de baja.");
            g.setRecipient(r);
            g.setRcptOneTime(false);
            g.setRcptName(r.fullName());
            g.setRcptPhone(r.getPhone());
            g.setRcptEmail(r.getEmail());
            g.setRcptClientCode(r.getClientCode());
            applyRcptAddress(g, r.getAddress() == null ? new Address() : r.getAddress());
            return;
        }
        g.setRcptClientCode(null);
        if (nr == null) throw ApiException.badRequest("RECIPIENT_REQUIRED", "Indica el destinatario.");
        if (nr.saveToCatalog()) {
            if (!CurrentUser.get().has(Permission.RECIPIENTS_MANAGE)) {
                throw ApiException.forbidden("No tienes permiso para guardar destinatarios en el catálogo.");
            }
            RecipientDto created = recipientService.create(new RecipientRequest(s.getId(), nr.firstName(), nr.lastName(), nr.phone(),
                    nr.email(), nr.address(), null, null, null, null, nr.allowProbableDuplicate(), null, null, null, null));
            g.setRecipient(recipients.getReferenceById(created.id()));
            g.setRcptOneTime(false);
        } else {
            g.setRecipient(null);
            g.setRcptOneTime(true);
        }
        g.setRcptName(Text.join(nr.firstName(), nr.lastName()));
        g.setRcptPhone(Text.trimToNull(nr.phone()));
        g.setRcptEmail(Text.trimToNull(nr.email()));
        applyRcptAddress(g, nr.address() == null ? new Address() : nr.address().toEntity());
    }

    /**
     * Con un destinatario del catálogo, la SUBRUTA (ej. CVA-01) y la plaza destino (CVA) salen de su registro si no se
     * capturaron. La referencia CD es otro dato y no se autollena.
     */
    private static void applyRecipientDefaults(Guide g) {
        if (g.getRecipient() == null) return;
        String sub = g.getRecipient().getSubRoute();
        if (g.getSubRoute() == null && sub != null) g.setSubRoute(sub);
        if (g.getDestinationCode() == null && g.getSubRoute() != null) {
            g.setDestinationCode(mx.salter.api.recipient.RecipientDtos.plazaOf(g.getSubRoute()));
        }
    }

    private static void applyRcptAddress(Guide g, Address a) {
        g.setRcptStreet(a.getStreet());
        g.setRcptNeighborhood(a.getNeighborhood());
        g.setRcptCity(a.getCity());
        g.setRcptState(a.getState());
        g.setRcptZip(a.getZip());
        g.setRcptRefs(a.getReferences());
    }

    /**
     * Datos de la guía y su "carrito" de bultos. Las PIEZAS siempre son la suma de las cantidades de los bultos:
     * no se asume 1 por defecto. Si se declara un total distinto a esa suma, se rechaza para que los totales nunca se
     * contradigan.
     */
    private void applyDetails(Guide g, String cd, String order, String subRoute, Integer declaredPieces, List<ItemInput> items,
                              String notes, boolean weightNotApplicable) {
        g.setCdReference(Text.trimToNull(cd));
        g.setOrderReference(Text.trimToNull(order));
        g.setSubRoute(mx.salter.api.recipient.RecipientDtos.normalizeSubRoute(subRoute));
        g.setNotes(Text.trimToNull(notes));
        g.setWeightNotApplicable(weightNotApplicable);
        if (items != null) {
            List<GuideItem> list = new ArrayList<>();
            for (ItemInput in : items) {
                GuideItem it = new GuideItem();
                String desc = Text.trimToNull(in.description());
                String unit = Text.trimToNull(in.unit());
                if (in.conceptId() != null) {
                    MerchandiseConcept c = concepts.findById(in.conceptId())
                            .orElseThrow(() -> ApiException.badRequest("INVALID_CONCEPT", "Concepto de mercancía no válido."));
                    it.setConceptId(c.getId());
                    if (desc == null) desc = c.getName();
                    if (unit == null) unit = c.getUnit();
                }
                if (desc == null) throw ApiException.badRequest("ITEM_DESCRIPTION", "Indica el tipo de bulto de cada renglón.");
                if (in.quantity().stripTrailingZeros().scale() > 0) {
                    throw ApiException.badRequest("ITEM_QUANTITY", "La cantidad de bultos debe ser un número entero (" + desc + ").");
                }
                it.setDescription(desc);
                it.setUnit(unit == null ? "PIEZA" : unit.toUpperCase());
                it.setQuantity(in.quantity());
                it.setWeightKg(weightNotApplicable ? null : in.weightKg());
                it.setDetail(Text.truncate(Text.trimToNull(in.detail()), 300));
                list.add(it);
            }
            g.replaceItems(list);
        } else if (weightNotApplicable) {
            g.getItems().forEach(i -> i.setWeightKg(null));
        }
        if (weightNotApplicable) g.setTotalWeightKg(null);
        int sum = g.getItems().stream().mapToInt(i -> i.getQuantity().intValue()).sum();
        Integer pieces = g.getItems().isEmpty() ? null : sum;
        if (declaredPieces != null && pieces != null && !declaredPieces.equals(pieces)) {
            throw ApiException.business("PACKAGE_COUNT_MISMATCH", "Las piezas declaradas (" + declaredPieces
                    + ") no coinciden con la suma de los bultos (" + pieces + ").").with("declared", declaredPieces).with("sum", pieces);
        }
        if (pieces != null && pieces > 9999) throw ApiException.badRequest("TOO_MANY_PIECES", "Máximo 9999 piezas por guía.");
        g.setPackageCount(pieces);
    }

    /** Tipos de servicio configurados (guide.services = "ORDINARIO:1,EXPRESS:0") con sus días para la fecha compromiso. */
    public Map<String, Integer> serviceDays() {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (String part : settings.get("guide.services", "ORDINARIO:1").split(",")) {
            String[] kv = part.trim().split(":");
            if (kv[0].isBlank()) continue;
            int days = 1;
            if (kv.length > 1) {
                try { days = Integer.parseInt(kv[1].trim()); } catch (NumberFormatException ignored) { }
            }
            m.put(kv[0].trim().toUpperCase(), Math.max(0, days));
        }
        if (m.isEmpty()) m.put("ORDINARIO", 1);
        return m;
    }

    private void applyShipping(Guide g, Sender s, ShippingInput in, boolean merge) {
        if (in == null) {
            if (merge) return;
            in = new ShippingInput(null, null, null, null, null);
        }
        String origin = upper(in.originCode());
        String dest = upper(in.destinationCode());
        String dims = Text.trimToNull(in.dimensions());
        String service = upper(in.serviceType());
        if (merge) {
            if (origin == null) origin = g.getOriginCode();
            if (dest == null) dest = g.getDestinationCode();
            if (dims == null) dims = g.getDimensions();
            if (service == null) service = g.getServiceType();
        }
        if (origin == null) origin = s.getPlazaCode();
        Map<String, Integer> services = serviceDays();
        if (service == null) service = services.keySet().iterator().next();
        if (!services.containsKey(service)) {
            throw ApiException.badRequest("INVALID_SERVICE", "Tipo de servicio no válido. Opciones: " + String.join(", ", services.keySet()) + ".");
        }
        boolean dimsNa = in.dimensionsNotApplicable() != null ? in.dimensionsNotApplicable() : merge && g.isDimensionsNotApplicable();
        g.setOriginCode(origin);
        g.setDestinationCode(dest);
        g.setDimensionsNotApplicable(dimsNa);
        g.setDimensions(dimsNa || dims == null ? null : dims.toUpperCase());
        g.setServiceType(service);
        if (in.commitmentDate() != null || !merge) g.setCommitmentDate(in.commitmentDate());
    }

    private int folioDigits() {
        try {
            return Math.max(4, Math.min(12, Integer.parseInt(settings.get("guide.folioDigits", "9").trim())));
        } catch (NumberFormatException e) {
            return 9;
        }
    }

    private static String upper(String v) {
        String t = Text.trimToNull(v);
        return t == null ? null : t.toUpperCase();
    }

    /** Campos obligatorios configurados para confirmar (guide.requiredFields). */
    public List<String> requiredFields() {
        return java.util.Arrays.stream(settings.get("guide.requiredFields", "").split(",")).map(String::trim).filter(x -> !x.isEmpty()).toList();
    }

    private void validateForConfirmation(Guide g) {
        List<String> missing = new ArrayList<>();
        if (g.getRcptName() == null || g.getRcptName().isBlank()) missing.add("nombre del destinatario");
        if (g.getItems().isEmpty()) missing.add("bultos (tipo y cantidad)");
        else if (g.getPackageCount() == null || g.getPackageCount() <= 0) missing.add("cantidad de piezas");
        for (String field : settings.get("guide.requiredFields", "").split(",")) {
            String f = field.trim();
            if (f.isEmpty()) continue;
            String value = switch (f) {
                case "rcptPhone" -> g.getRcptPhone();
                case "rcptStreet" -> g.getRcptStreet();
                case "rcptNeighborhood" -> g.getRcptNeighborhood();
                case "rcptCity" -> g.getRcptCity();
                case "rcptState" -> g.getRcptState();
                case "rcptZip" -> g.getRcptZip();
                case "cdReference" -> g.getCdReference();
                case "orderReference" -> g.getOrderReference();
                case "originCode" -> g.getOriginCode();
                case "destinationCode" -> g.getDestinationCode();
                case "dimensions" -> g.isDimensionsNotApplicable() ? "NO APLICA" : g.getDimensions();
                case "totalWeight" -> g.isWeightNotApplicable() ? "NO APLICA" : g.getTotalWeightKg() == null ? null : g.getTotalWeightKg().toPlainString();
                case "subRoute" -> g.getSubRoute();
                default -> "n/a";
            };
            if (value == null || value.isBlank()) missing.add(FIELD_LABELS.getOrDefault(f, f));
        }
        if (!missing.isEmpty()) {
            throw ApiException.business("INCOMPLETE_GUIDE", "Para confirmar falta: " + String.join(", ", missing) + ".")
                    .with("missing", missing);
        }
    }

    private static final Map<String, String> FIELD_LABELS = Map.ofEntries(
            Map.entry("rcptPhone", "teléfono del destinatario"),
            Map.entry("rcptStreet", "calle del destinatario"),
            Map.entry("rcptNeighborhood", "colonia del destinatario"),
            Map.entry("rcptCity", "ciudad del destinatario"),
            Map.entry("rcptState", "estado del destinatario"),
            Map.entry("rcptZip", "código postal del destinatario"),
            Map.entry("cdReference", "referencia CD"),
            Map.entry("subRoute", "subruta"),
            Map.entry("orderReference", "referencia de pedido"),
            Map.entry("originCode", "plaza de origen"),
            Map.entry("destinationCode", "plaza de destino"),
            Map.entry("dimensions", "dimensiones"),
            Map.entry("totalWeight", "peso"));

    private static Map<String, Object> snapshotForAudit(Guide g) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("destinatario", g.getRcptName());
        m.put("telefono", g.getRcptPhone());
        m.put("calle", g.getRcptStreet());
        m.put("colonia", g.getRcptNeighborhood());
        m.put("ciudad", g.getRcptCity());
        m.put("estado", g.getRcptState());
        m.put("cp", g.getRcptZip());
        m.put("referenciaCD", g.getCdReference());
        m.put("subruta", g.getSubRoute());
        m.put("pedido", g.getOrderReference());
        m.put("piezas", g.getPackageCount());
        m.put("peso", g.isWeightNotApplicable() ? "NO APLICA" : g.getTotalWeightKg());
        m.put("origen", g.getOriginCode());
        m.put("destino", g.getDestinationCode());
        m.put("dimensiones", g.isDimensionsNotApplicable() ? "NO APLICA" : g.getDimensions());
        m.put("servicio", g.getServiceType());
        m.put("fechaCompromiso", g.getCommitmentDate());
        m.put("notas", g.getNotes());
        m.put("conceptos", g.getItems().stream().map(i -> i.getQuantity().stripTrailingZeros().toPlainString() + " " + i.getDescription()
                + (i.getDetail() == null ? "" : " (" + i.getDetail() + ")")).toList());
        return m;
    }

    // ───────────────────────── Pedidos duplicados ─────────────────────────

    /** Números de pedido de un texto libre: "8832824, 8833542" → [8832824, 8833542]. */
    public static java.util.Set<String> orderNumbers(String orderReference) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        if (orderReference == null) return out;
        for (String t : orderReference.toUpperCase(java.util.Locale.ROOT).split("[^A-Z0-9-]+")) {
            if (t.length() >= 3) out.add(t);
        }
        return out;
    }

    /** Guías vigentes del remitente que ya tienen alguno de esos pedidos (sin contar la guía {@code excludeId}). */
    @Transactional(readOnly = true)
    public List<Guide> findDuplicateOrders(Long senderId, java.util.Collection<String> orders, Long excludeId) {
        java.util.Map<Long, Guide> found = new java.util.LinkedHashMap<>();
        for (String o : orders) {
            for (Guide g : guides.findActiveByOrderLike(senderId, "%" + o + "%")) {
                if (!g.getId().equals(excludeId) && orderNumbers(g.getOrderReference()).contains(o)) found.putIfAbsent(g.getId(), g);
            }
        }
        return new ArrayList<>(found.values());
    }

    private void rejectDuplicateOrders(Long senderId, String orderReference, Long excludeId) {
        java.util.Set<String> orders = orderNumbers(orderReference);
        if (orders.isEmpty()) return;
        List<Guide> dups = findDuplicateOrders(senderId, orders, excludeId);
        if (dups.isEmpty()) return;
        List<String> repeated = orders.stream().filter(o -> dups.stream().anyMatch(g -> orderNumbers(g.getOrderReference()).contains(o))).toList();
        Guide first = dups.get(0);
        throw ApiException.conflict("DUPLICATE_ORDER", (repeated.size() == 1 ? "El pedido " + repeated.get(0) + " ya está" : "Los pedidos " + String.join(", ", repeated) + " ya están")
                        + " en la guía " + first.displayReference() + " (" + first.getRcptName() + ").")
                .with("orders", repeated)
                .with("guides", dups.stream().map(g -> java.util.Map.of("id", g.getId(), "reference", g.displayReference(),
                        "recipient", g.getRcptName() == null ? "" : g.getRcptName(), "status", g.getStatus().getLabel())).toList());
    }

    // ───────────────────────── Mapeo ─────────────────────────

    public static GuideSummaryDto toSummary(Guide g) {
        return new GuideSummaryDto(g.getId(), g.getFolio(), g.displayReference(), g.getStatus(), g.getStatus().getLabel(),
                g.getSender().getId(), g.getSenderName(), g.getRecipient() == null ? null : g.getRecipient().getId(),
                g.getRcptName(), g.getRcptPhone(), g.getRcptCity(), g.getCdReference(), g.getOrderReference(), g.getPackageCount(),
                g.getOriginCode(), g.getDestinationCode(), g.getShift() == null ? null : new Ref(g.getShift().getId(), g.getShift().getName()),
                new Ref(g.getCreatedBy().getId(), g.getCreatedBy().getFullName()),
                g.getCreatedAt(), g.getConfirmedAt(), g.getVersion(), g.getSubRoute(), routeRef(g.getShippingRoute()));
    }

    static Ref routeRef(mx.salter.api.route.ShippingRoute r) {
        return r == null ? null : new Ref(r.getId(), r.label());
    }

    public GuideDto toDto(Guide g) {
        SalterPrincipal p = CurrentUser.get();
        var mg = manifestGuides.findByGuideIdAndActiveTrue(g.getId()).orElse(null);
        var asg = assignments.findByGuideIdAndActiveTrue(g.getId()).orElse(null);
        var rec = receptions.findByGuideId(g.getId()).orElse(null);
        var del = deliveries.findByGuideId(g.getId()).orElse(null);
        var inc = incidents.findOpenByGuide(g.getId()).orElse(null);
        boolean courierView = !p.hasAny(Permission.GUIDES_VIEW_ALL) && access.isAssignedCourier(p, g);
        return new GuideDto(g.getId(), g.getFolio(), g.displayReference(), g.getStatus(), g.getStatus().getLabel(),
                g.getSender().getId(),
                new PartyDto(g.getSenderName(), g.getSenderContact(), g.getSenderPhone(), null,
                        new AddressDto(g.getSenderStreet(), g.getSenderNeighborhood(), g.getSenderCity(), g.getSenderState(), g.getSenderZip(), null), null),
                g.getRecipient() == null ? null : g.getRecipient().getId(), g.isRcptOneTime(),
                new PartyDto(g.getRcptName(), null, g.getRcptPhone(), g.getRcptEmail(),
                        new AddressDto(g.getRcptStreet(), g.getRcptNeighborhood(), g.getRcptCity(), g.getRcptState(), g.getRcptZip(), g.getRcptRefs()), g.getRcptClientCode()),
                g.getShift() == null ? null : new Ref(g.getShift().getId(), g.getShift().getName()),
                g.getCdReference(), g.getOrderReference(), g.getPackageCount(), g.getTotalWeightKg(),
                new ShippingDto(g.getOriginCode(), g.getDestinationCode(), g.getDimensions(), g.getServiceType(), g.getCommitmentDate(),
                        g.isWeightNotApplicable(), g.isDimensionsNotApplicable()),
                g.getNotes(),
                g.getItems().stream().map(i -> new ItemDto(i.getId(), i.getPosition(), i.getConceptId(), i.getDescription(),
                        i.getQuantity(), i.getUnit(), i.getWeightKg(), i.getDetail())).toList(),
                ref(g.getCreatedBy()), g.getCreatedAt(), g.getUpdatedAt(), g.getConfirmedAt(), ref(g.getConfirmedBy()),
                g.getCancelledAt(), ref(g.getCancelledBy()), g.getCancelReason(),
                mg == null ? null : new ManifestRef(mg.getManifest().getId(), mg.getManifest().getNumber(), mg.getManifest().getStatus().name(),
                        mg.isTravels(), routeRef(mg.getManifest().getShippingRoute())),
                asg == null ? null : new AssignmentDto(asg.getCourier().getId(), asg.getCourier().getName(), asg.getCourier().getPhone(),
                        asg.getAssignedAt(), asg.getRouteOrder()),
                rec == null ? null : new ReceptionDto(rec.getReceivedAt(), rec.getReceivedBy(), rec.getLocation(), rec.getReceivedCount(),
                        rec.isHasDifferences(), rec.getDifferences(), rec.getNotes()),
                del == null ? null : new DeliveryDto(del.getDeliveredAt(), del.getDeliveredBy(), del.getReceivedByName(), del.getNotes()),
                inc == null ? null : inc.getId(),
                movements.findByGuideIdOrderByOccurredAtAscIdAsc(g.getId()).stream()
                        .map(m -> courierView || p.has(Permission.SHIPMENTS_OWN) && !p.has(Permission.GUIDES_VIEW_ALL)
                                ? new MovementDto(m.getId(), m.getType(), m.getType().getLabel(), m.getFromStatus(), m.getToStatus(),
                                m.getToStatus().getLabel(), null, m.getOccurredAt(), m.getLocation(), m.getNotes(), null)
                                : MovementDto.of(m))
                        .toList(),
                allowedActions(p, g, mg != null, asg != null), g.getVersion(), g.getSubRoute(), routeRef(g.getShippingRoute()),
                packages.findByGuideIdOrderByIdAsc(g.getId()).stream()
                        .map(x -> new GuideDtos.PackageDto(x.getLpn(), x.getPackageType(), x.getOrderNumber())).toList(),
                g.getImportBatchId(), g.getCurrentLocation(),
                g.getRecipient() == null || g.getRecipient().getLatitude() == null ? null
                        : new GuideDtos.LocationDto(g.getRecipient().getLatitude(), g.getRecipient().getLongitude(), g.getRecipient().isLocationVerified()));
    }

    private static Ref ref(User u) {
        return u == null ? null : new Ref(u.getId(), u.getFullName());
    }

    private List<String> allowedActions(SalterPrincipal p, Guide g, boolean inManifest, boolean assigned) {
        List<String> a = new ArrayList<>();
        boolean own = g.getCreatedBy().getId().equals(p.userId());
        GuideStatus s = g.getStatus();
        if (s == GuideStatus.BORRADOR && (own || p.has(Permission.GUIDES_VIEW_ALL)) && p.has(Permission.GUIDES_CREATE)) a.add("EDIT");
        // Provisional (borrador en un manifiesto): el folio lo da el cierre del manifiesto, no se confirma suelta.
        if (s == GuideStatus.BORRADOR && !inManifest && p.has(Permission.GUIDES_CONFIRM) && (own || p.has(Permission.GUIDES_VIEW_ALL))) a.add("CONFIRM");
        if (s.canTransitionTo(GuideStatus.CANCELADA) && (!inManifest || s == GuideStatus.BORRADOR)
                && (p.has(Permission.GUIDES_CANCEL) || (own && s == GuideStatus.BORRADOR))) a.add("CANCEL");
        if (s == GuideStatus.CONFIRMADA && "ADMIN".equals(p.roleCode()) && p.has(Permission.GUIDES_CORRECT)) a.add("CORRECT");
        if ((s == GuideStatus.BORRADOR || s == GuideStatus.CONFIRMADA || s == GuideStatus.RETENIDA) && p.has(Permission.ROUTES_REASSIGN)
                && (!inManifest || manifestGuides.findByGuideIdAndActiveTrue(g.getId()).map(x -> x.getManifest().getStatus() == mx.salter.api.manifest.Manifest.Status.BORRADOR).orElse(true))) {
            a.add("CHANGE_ROUTE");
        }
        if (s != GuideStatus.BORRADOR && !s.isTerminal() && p.has(Permission.ROUTES_REASSIGN)) a.add("TRANSFER");
        if (s.canTransitionTo(GuideStatus.RETENIDA) && p.has(Permission.GUIDES_HOLD)) a.add("HOLD");
        if (s == GuideStatus.RETENIDA && p.has(Permission.GUIDES_HOLD)) a.add("RELEASE");
        if (s == GuideStatus.EN_TRANSITO && p.has(Permission.RECEPTION_CONFIRM)) a.add("RECEIVE");
        boolean canDeliverStatus = s == GuideStatus.RECIBIDA_DESTINO
                || (s == GuideStatus.EN_TRANSITO && !settings.getBool("delivery.requireReception", true));
        if (canDeliverStatus && (p.has(Permission.DELIVERIES_ANY) || access.isAssignedCourier(p, g))) a.add("DELIVER");
        if ((s == GuideStatus.EN_TRANSITO || s == GuideStatus.RECIBIDA_DESTINO) && p.has(Permission.INCIDENTS_CREATE)) a.add("REPORT_INCIDENT");
        if (!s.isTerminal() && s != GuideStatus.BORRADOR && p.has(Permission.ASSIGNMENTS_MANAGE)) a.add(assigned ? "REASSIGN" : "ASSIGN");
        if (s != GuideStatus.BORRADOR && s != GuideStatus.CANCELADA) a.add("PDF");
        return a;
    }

    static BigDecimal zeroIfNull(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
