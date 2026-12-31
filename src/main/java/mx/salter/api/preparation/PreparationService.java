package mx.salter.api.preparation;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import mx.salter.api.audit.AuditService;
import mx.salter.api.auth.AuthDtos.Ref;
import mx.salter.api.common.AddressDto;
import mx.salter.api.common.AddressKeys;
import mx.salter.api.common.ApiException;
import mx.salter.api.common.Clocks;
import mx.salter.api.common.PageResponse;
import mx.salter.api.common.Paging;
import mx.salter.api.common.Text;
import mx.salter.api.guide.Guide;
import mx.salter.api.guide.GuideImportBatch;
import mx.salter.api.guide.GuideImportBatchRepository;
import mx.salter.api.guide.GuideImportService;
import mx.salter.api.guide.GuideImportService.CommitGroup;
import mx.salter.api.guide.GuideImportService.CommitItem;
import mx.salter.api.guide.GuideImportService.CommitPackage;
import mx.salter.api.guide.GuideImportService.IgnoredRow;
import mx.salter.api.guide.GuideImportService.ImportGroup;
import mx.salter.api.guide.GuideImportService.ImportPreview;
import mx.salter.api.guide.GuideImportService.TypeCount;
import mx.salter.api.guide.GuideService;
import mx.salter.api.guide.ReportRows;
import mx.salter.api.manifest.Manifest;
import mx.salter.api.preparation.ManifestPreparation.Status;
import mx.salter.api.preparation.PreparationDtos.CancelRequest;
import mx.salter.api.preparation.PreparationDtos.ConfirmRequest;
import mx.salter.api.preparation.PreparationDtos.Count;
import mx.salter.api.preparation.PreparationDtos.ImportResult;
import mx.salter.api.preparation.PreparationDtos.OrderRequest;
import mx.salter.api.preparation.PreparationDtos.PreparationDto;
import mx.salter.api.preparation.PreparationDtos.PreparationSummary;
import mx.salter.api.preparation.PreparationDtos.RouteRequest;
import mx.salter.api.preparation.PreparationDtos.RowDto;
import mx.salter.api.preparation.PreparationDtos.RowRequest;
import mx.salter.api.preparation.PreparationDtos.SettingsRequest;
import mx.salter.api.preparation.PreparationDtos.Sibling;
import mx.salter.api.preparation.PreparationDtos.Totals;
import mx.salter.api.preparation.PreparationRow.Data;
import mx.salter.api.preparation.PreparationRow.Item;
import mx.salter.api.preparation.PreparationRow.Origin;
import mx.salter.api.preparation.PreparationRow.Source;
import mx.salter.api.recipient.Recipient;
import mx.salter.api.recipient.RecipientDtos;
import mx.salter.api.recipient.RecipientDtos.RecipientDto;
import mx.salter.api.recipient.RecipientRepository;
import mx.salter.api.recipient.RecipientService;
import mx.salter.api.route.RouteService;
import mx.salter.api.route.ShippingRoute;
import mx.salter.api.security.CurrentUser;
import mx.salter.api.security.Permission;
import mx.salter.api.security.SalterPrincipal;
import mx.salter.api.sender.Sender;
import mx.salter.api.sender.SenderService;
import mx.salter.api.user.User;
import mx.salter.api.user.UserRepository;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

/**
 * Preparación de manifiestos: importar el Excel la GUARDA de inmediato y cada cambio posterior también, hasta que
 * alguien confirma de forma explícita y se generan las guías. La lectura del archivo y la creación de guías son las
 * de {@link GuideImportService} y {@link GuideService}; aquí sólo se conserva y edita la propuesta.
 */
@Service
public class PreparationService {
    private final ManifestPreparationRepository preparations;
    private final GuideImportBatchRepository batches;
    private final GuideImportService importer;
    private final GuideService guideService;
    private final SenderService senders;
    private final RecipientService recipientService;
    private final RecipientRepository recipients;
    private final RouteService routes;
    private final UserRepository users;
    private final AuditService audit;
    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;
    private final ZoneId zone;

    public PreparationService(ManifestPreparationRepository preparations, GuideImportBatchRepository batches, GuideImportService importer,
                              GuideService guideService, SenderService senders, RecipientService recipientService,
                              RecipientRepository recipients, RouteService routes, UserRepository users, AuditService audit,
                              NamedParameterJdbcTemplate jdbc, Clock clock, ZoneId zone) {
        this.preparations = preparations;
        this.batches = batches;
        this.importer = importer;
        this.guideService = guideService;
        this.senders = senders;
        this.recipientService = recipientService;
        this.recipients = recipients;
        this.routes = routes;
        this.users = users;
        this.audit = audit;
        this.jdbc = jdbc;
        this.clock = clock;
        this.zone = zone;
    }

    // ───────────────────────── Importar = guardar ─────────────────────────

    /**
     * Lee el Excel y guarda una preparación por ruta de embarque. Volver a subir el mismo archivo CONTINÚA la que esté
     * abierta: conserva lo editado, agrega los clientes que antes no venían y avisa si cambió alguna cantidad.
     */
    @Transactional
    public ImportResult importFile(MultipartFile file, Long senderId) {
        ImportPreview pv = importer.preview(file, senderId);
        Sender sender = senders.requireAccessible(pv.senderId());
        GuideImportBatch batch = importer.batchFor(sender.getId(), pv.fileKey(), pv.fileName(), pv.load(), pv.declaredPackages());
        batches.lockById(batch.getId());
        List<ManifestPreparation> open = openOf(batch.getId());
        boolean resumed = !open.isEmpty();
        if (!resumed && pv.groups().stream().allMatch(g -> g.existingGuideId() != null)) {
            throw ApiException.conflict("ALREADY_IMPORTED", "Las guías de este archivo ya se generaron ("
                    + pv.groups().get(0).existingFolio() + (pv.groups().size() > 1 ? " y " + (pv.groups().size() - 1) + " más" : "")
                    + "). Consúltalas en Guías o en su manifiesto.");
        }
        List<String> messages = new ArrayList<>();
        if (resumed) {
            open.forEach(p -> preparations.lockById(p.getId()));
            messages.addAll(reconcile(open, pv));
            if (pv.declaredPackages() != null) batch.setDeclaredPackages(pv.declaredPackages());
        }
        Map<UUID, PreparationRow> known = new HashMap<>();
        open.forEach(p -> p.getRows().forEach(r -> known.put(r.getRequestId(), r)));
        Map<Long, ManifestPreparation> byRoute = new LinkedHashMap<>();
        open.forEach(p -> byRoute.put(routeId(p.getShippingRoute()), p));
        Set<ManifestPreparation> touched = new LinkedHashSet<>();
        int added = 0;
        for (ImportGroup g : pv.groups()) {
            UUID requestId = UUID.fromString(g.requestId());
            PreparationRow before = known.get(requestId);
            if (before != null) {
                if (before.getOrigin() != null && before.getOrigin().pieces() != g.packages()) {
                    messages.add(g.clientName() + ": el archivo ahora trae " + g.packages() + " piezas y antes "
                            + before.getOrigin().pieces() + ". Se conservó lo que ya estaba guardado; corrígelo si hace falta.");
                }
                continue;
            }
            String clientRoute = g.recipient() != null && Text.trimToNull(g.recipient().route()) != null ? g.recipient().route() : g.route();
            ShippingRoute route = sender.getDefaultShippingRoute() != null ? sender.getDefaultShippingRoute()
                    : routes.findActiveByClientRoute(clientRoute).orElse(null);
            ManifestPreparation p = byRoute.computeIfAbsent(routeId(route), k -> newPreparation(batch, sender, route, pv));
            addRow(p, fromGroup(g));
            touched.add(p);
            added++;
        }
        for (ManifestPreparation p : touched) {
            touch(p);
            preparations.saveAndFlush(p);
            audit.record(resumed ? "PREPARATION_UPDATED" : "PREPARATION_CREATED", "MANIFEST_PREPARATION", p.getId(),
                    Map.of("number", p.number(), "batchId", batch.getId(), "guides", p.getRows().size()));
        }
        if (resumed) {
            messages.add(0, "Este archivo ya estaba en preparación: continúas donde se quedó."
                    + (added > 0 ? " Se agregaron " + added + " guía(s) que no venían antes." : ""));
        }
        List<ManifestPreparation> all = byRoute.values().stream().sorted((a, b) -> b.getRows().size() - a.getRows().size()).toList();
        return new ImportResult(resumed, messages, all.stream().map(PreparationService::sibling).toList(), toDto(all.get(0)));
    }

    /**
     * Corrige lo guardado con una lectura anterior equivocada del MISMO archivo: un «cliente» que ya no aparece y cuyos LPN
     * ahora son de otro (la firma del chofer, la segunda línea de un nombre). Sus bultos pasan al cliente correcto y se
     * conserva lo que el usuario haya editado en él.
     */
    private List<String> reconcile(List<ManifestPreparation> open, ImportPreview pv) {
        Set<UUID> current = pv.groups().stream().map(g -> UUID.fromString(g.requestId())).collect(Collectors.toSet());
        Set<String> inFile = pv.groups().stream().flatMap(g -> g.lpns().stream()).collect(Collectors.toSet());
        Map<UUID, PreparationRow> known = new HashMap<>();
        List<PreparationRow> stale = new ArrayList<>();
        Set<String> pending = new HashSet<>();
        for (ManifestPreparation p : open) {
            for (PreparationRow row : p.getRows()) {
                known.put(row.getRequestId(), row);
                Set<String> lpns = lpnsOf(row);
                if (row.getSource() == Source.EXCEL && !current.contains(row.getRequestId()) && !lpns.isEmpty() && inFile.containsAll(lpns)) stale.add(row);
            }
            if (p.getIgnoredRows() != null) p.getIgnoredRows().stream().filter(IgnoredRow::reupload).forEach(x -> pending.addAll(x.lpns()));
        }
        List<String> messages = new ArrayList<>();
        Set<PreparationRow> reused = new HashSet<>();
        Map<ManifestPreparation, List<String>> changes = new LinkedHashMap<>();
        for (ImportGroup g : pv.groups()) {
            Set<String> lpns = new HashSet<>(g.lpns());
            List<PreparationRow> donors = stale.stream().filter(x -> lpnsOf(x).stream().anyMatch(lpns::contains)).toList();
            if (donors.isEmpty() && lpns.stream().noneMatch(pending::contains)) continue;
            PreparationRow row = known.get(UUID.fromString(g.requestId()));
            if (row == null) {
                // El mismo cliente con el nombre o el domicilio que antes se leyó a medias.
                Set<String> orders = Set.copyOf(g.orders());
                row = donors.stream().filter(x -> !reused.contains(x) && x.getOrigin().orders().stream().anyMatch(orders::contains)).findFirst().orElse(null);
            }
            if (row == null) continue; // se agrega como cualquier cliente nuevo del archivo
            reused.add(row);
            int before = row.getData().pieces();
            if (!update(row, fromGroup(g))) {
                messages.add(g.clientName() + ": el archivo trae " + g.packages() + " piezas y la guía tiene " + before
                        + " editadas a mano. Se conservó tu cantidad; corrígela si hace falta.");
            }
            changes.computeIfAbsent(row.getPreparation(), k -> new ArrayList<>())
                    .add(g.clientName() + ": " + before + " → " + row.getData().pieces() + " piezas");
        }
        List<String> removed = new ArrayList<>();
        for (PreparationRow row : stale) {
            if (reused.contains(row)) continue;
            ManifestPreparation p = row.getPreparation();
            removed.add("«" + row.getData().clientName() + "»");
            changes.computeIfAbsent(p, k -> new ArrayList<>()).add("Se quitó " + row.getData().clientName() + " (LPN " + String.join(", ", lpnsOf(row)) + ")");
            p.getRows().remove(row);
            renumber(p);
        }
        for (ManifestPreparation p : open) {
            p.setIgnoredRows(pv.ignoredRows());
            if (!changes.containsKey(p)) continue;
            audit.record("PREPARATION_CORRECTED", "MANIFEST_PREPARATION", p.getId(), Map.of("number", p.number(), "changes", changes.get(p)));
            touch(p);
            preparations.saveAndFlush(p);
        }
        if (!changes.isEmpty()) {
            messages.add(0, "Se corrigió la lectura anterior de este archivo."
                    + (removed.isEmpty() ? "" : " " + String.join(", ", removed) + " no era un cliente: sus bultos pasaron al cliente que les corresponde."));
        }
        return messages;
    }

    /** Actualiza un renglón con la lectura correcta sin pisar lo editado; {@code false} si la cantidad se había cambiado a mano. */
    private static boolean update(PreparationRow row, PreparationRow fresh) {
        Data d = row.getData(), f = fresh.getData();
        Origin o = row.getOrigin();
        boolean sameItems = o == null || d.items().equals(o.types().stream().map(t -> new Item(Text.truncate(t.name(), 60), t.quantity())).toList());
        boolean sameOrders = o == null || Text.normalize(d.orders()).equals(Text.normalize(Text.truncate(String.join(", ", o.orders()), 500)));
        boolean sameName = Text.normalize(f.clientName()).startsWith(Text.normalize(d.clientName()));
        boolean samePlace = d.address() == null || f.address() == null || Objects.equals(d.address().street(), f.address().street());
        if (row.getRecipientId() == null && d.branchOfId() == null && sameName && samePlace) row.setRecipientId(fresh.getRecipientId());
        row.setRequestId(fresh.getRequestId());
        row.setData(new Data(sameName ? f.clientName() : d.clientName(), samePlace ? f.address() : d.address(), sameOrders ? f.orders() : d.orders(),
                d.route() == null ? f.route() : d.route(), d.subRoute() == null ? f.subRoute() : d.subRoute(),
                d.destinationCode() == null ? f.destinationCode() : d.destinationCode(), sameItems ? f.items() : d.items(), f.packages(), d.notes(),
                d.allowDuplicateOrder(), d.routeChangeReason(), d.branchOfId()));
        row.setOrigin(fresh.getOrigin());
        return sameItems;
    }

    private static Set<String> lpnsOf(PreparationRow row) {
        if (row.getData().packages() == null) return Set.of();
        return row.getData().packages().stream().map(CommitPackage::lpn).filter(Objects::nonNull).collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * Retira de las preparaciones ABIERTAS los renglones que una versión anterior tomó por clientes y son
     * rótulos del reporte («Chofer | Embarcador», «____ | ____»). Sus LPN quedan anotados y la preparación no se puede
     * generar hasta volver a subir el archivo, que dice de quién son. No toca guías, folios ni manifiestos.
     */
    @Transactional
    public int repairMisread() {
        int fixed = 0;
        for (Long id : jdbc.queryForList("select id from manifest_preparations where status = 'EN_PREPARACION' order by id", Map.of(), Long.class)) {
            ManifestPreparation p = preparations.lockById(id).orElseThrow();
            List<PreparationRow> wrong = p.getStatus() != Status.EN_PREPARACION ? List.of() : p.getRows().stream()
                    .filter(r -> r.getSource() == Source.EXCEL && r.getRecipientId() == null && ReportRows.isOperational(r.getData().clientName(), r.getData().orders()))
                    .toList();
            if (wrong.isEmpty()) continue;
            List<IgnoredRow> ignored = new ArrayList<>(p.getIgnoredRows() == null ? List.of() : p.getIgnoredRows());
            for (PreparationRow r : wrong) {
                ignored.add(new IgnoredRow(0, Text.join(r.getData().clientName(), r.getData().orders()), "Firma o rótulo del reporte, no es un cliente",
                        List.copyOf(lpnsOf(r)), !lpnsOf(r).isEmpty()));
                p.getRows().remove(r);
            }
            renumber(p);
            p.setIgnoredRows(ignored);
            p.setVersion(p.getVersion() + 1);
            p.setUpdatedAt(clock.instant());
            preparations.saveAndFlush(p);
            audit.record("PREPARATION_CORRECTED", "MANIFEST_PREPARATION", p.getId(), Map.of("number", p.number(), "automatic", true, "changes",
                    wrong.stream().map(r -> "Se quitó " + Text.join(r.getData().clientName(), r.getData().orders()) + " (LPN " + String.join(", ", lpnsOf(r)) + ")").toList()));
            fixed += wrong.size();
        }
        return fixed;
    }

    private ManifestPreparation newPreparation(GuideImportBatch batch, Sender sender, ShippingRoute route, ImportPreview pv) {
        ManifestPreparation p = new ManifestPreparation();
        p.setBatch(batch);
        p.setSender(sender);
        p.setShippingRoute(route);
        p.setFileRoute(Text.truncate(pv.route(), 20));
        p.setDefaultDestination(pv.defaultDestination());
        p.setIgnoredRows(pv.ignoredRows());
        return create(p);
    }

    private ManifestPreparation create(ManifestPreparation p) {
        p.setCreatedBy(users.getReferenceById(CurrentUser.get().userId()));
        touch(p);
        return preparations.saveAndFlush(p);
    }

    private static PreparationRow fromGroup(ImportGroup g) {
        RecipientDto r = g.recipient();
        String sub = r != null ? r.subRoute() : g.suggestedSubRoute();
        List<String> warnings = new ArrayList<>(g.warnings());
        if ("PROBABLE".equals(g.matchType()) && r != null) {
            warnings.add("Se relacionó con «" + r.fullName() + "» del catálogo porque el nombre y el C.P. se parecen: verifica que sea el mismo.");
        }
        PreparationRow row = new PreparationRow();
        row.setRequestId(UUID.fromString(g.requestId()));
        row.setSource(Source.EXCEL);
        row.setIncluded(g.existingGuideId() == null);
        row.setRecipientId(r == null ? null : r.id());
        row.setData(new Data(Text.truncate(g.clientName(), 120), g.address(), Text.truncate(String.join(", ", g.orders()), 500),
                Text.truncate(g.route(), 20), sub, sub == null ? null : RecipientDtos.plazaOf(sub),
                g.types().stream().map(t -> new Item(Text.truncate(t.name(), 60), t.quantity())).toList(),
                g.packageLines().stream().map(l -> new CommitPackage(Text.truncate(l.lpn(), 60), Text.truncate(l.type(), 60),
                        Text.truncate(l.order(), 40))).toList(), null, false, null, null));
        row.setOrigin(new Origin(g.packages(), g.types(), g.orders(), g.addressText(), g.matchType(),
                g.suggestions().stream().map(RecipientDto::id).toList(), g.branch(), g.branchCount(), warnings, g.notes()));
        return row;
    }

    // ───────────────────────── Consultar ─────────────────────────

    @Transactional(readOnly = true)
    public PageResponse<PreparationSummary> search(Status status, Long senderId, Long routeId, Long userId, LocalDate from, LocalDate to,
                                                   Integer page, Integer size) {
        SalterPrincipal p = CurrentUser.get();
        Long scoped = p.restrictedToSender() ? senders.requireAccessible(senderId).getId() : senderId;
        Instant f = Clocks.startOfDay(from == null ? LocalDate.of(2000, 1, 1) : from, zone);
        Instant t = Clocks.endOfDayExclusive(to == null ? LocalDate.of(2999, 12, 31) : to, zone);
        return PageResponse.of(preparations.search(status, scoped, routeId, userId, f, t,
                Paging.of(page, size, Sort.by(Sort.Direction.DESC, "updatedAt", "id"))), x -> {
            Totals tot = totals(x, 0);
            return new PreparationSummary(x.getId(), x.number(), new Ref(x.getSender().getId(), x.getSender().getName()),
                    routeRef(x.getShippingRoute()), x.getStatus(), x.getBatch().getFileName(), x.getBatch().getLoadCode(), tot.total(),
                    tot.manual().guides(), manifestRef(x.getManifest()), userRef(x.getCreatedBy()), x.getCreatedAt(),
                    userRef(x.getUpdatedBy()), x.getUpdatedAt());
        });
    }

    /** Usuarios que han preparado manifiestos (para el filtro), dentro del alcance de quien consulta. */
    @Transactional(readOnly = true)
    public List<Ref> creators() {
        SalterPrincipal p = CurrentUser.get();
        MapSqlParameterSource ps = new MapSqlParameterSource();
        String where = "";
        if (p.restrictedToSender()) {
            where = " where p.sender_id = :s";
            ps.addValue("s", senders.requireAccessible(null).getId());
        }
        return jdbc.query("select distinct u.id, u.full_name from manifest_preparations p join users u on u.id = p.created_by" + where
                + " order by u.full_name", ps, (rs, i) -> new Ref(rs.getLong(1), rs.getString(2)));
    }

    @Transactional(readOnly = true)
    public PreparationDto get(Long id) {
        return toDto(visible(preparations.findById(id).orElse(null)));
    }

    // ───────────────────────── Editar (cada cambio queda guardado) ─────────────────────────

    @Transactional
    public PreparationDto updateSettings(Long id, SettingsRequest req) {
        ManifestPreparation p = lockOpen(id, req.version());
        p.setNotes(Text.trimToNull(req.notes()));
        String dest = Text.trimToNull(req.defaultDestination());
        p.setDefaultDestination(dest == null ? null : dest.toUpperCase());
        String service = Text.trimToNull(req.serviceType());
        if (service != null && !guideService.serviceDays().containsKey(service.toUpperCase())) {
            throw ApiException.badRequest("INVALID_SERVICE", "Tipo de servicio no válido.");
        }
        p.setServiceType(service == null ? null : service.toUpperCase());
        p.setKeepLpn(req.keepLpn());
        p.setNotesFromFile(req.notesFromFile());
        return saved(p);
    }

    /** Agrega una guía que no venía en el Excel, a la MISMA preparación (y por lo tanto al mismo manifiesto). */
    @Transactional
    public PreparationDto addRow(Long id, RowRequest req) {
        ManifestPreparation p = lockVisible(id);
        UUID requestId = req.requestId() == null ? UUID.randomUUID() : req.requestId();
        if (p.getRows().stream().anyMatch(r -> r.getRequestId().equals(requestId))) return toDto(p); // reintento
        requireOpen(p, req.version());
        PreparationRow row = new PreparationRow();
        row.setRequestId(requestId);
        row.setSource(Source.MANUAL);
        apply(p, row, req);
        requireCompleteManual(row);
        addRow(p, row);
        audit.record("PREPARATION_GUIDE_ADDED", "MANIFEST_PREPARATION", p.getId(),
                Map.of("number", p.number(), "client", row.getData().clientName(), "pieces", row.getData().pieces()));
        return saved(p);
    }

    @Transactional
    public PreparationDto updateRow(Long id, Long rowId, RowRequest req) {
        ManifestPreparation p = lockOpen(id, req.version());
        PreparationRow row = row(p, rowId);
        apply(p, row, req);
        if (row.getSource() == Source.MANUAL) requireCompleteManual(row);
        return saved(p);
    }

    /** Sólo se eliminan las agregadas a mano; las del Excel se excluyen para no perder la comparación con el archivo. */
    @Transactional
    public PreparationDto removeRow(Long id, Long rowId, Long version) {
        ManifestPreparation p = lockOpen(id, version);
        PreparationRow row = row(p, rowId);
        if (row.getSource() != Source.MANUAL) {
            throw ApiException.business("EXCEL_ROW", "Las guías que vienen del Excel no se eliminan: desmárcalas para que no se generen.");
        }
        p.getRows().remove(row);
        renumber(p);
        audit.record("PREPARATION_GUIDE_REMOVED", "MANIFEST_PREPARATION", p.getId(),
                Map.of("number", p.number(), "client", row.getData().clientName(), "pieces", row.getData().pieces()));
        return saved(p);
    }

    /** Orden de las guías: es el orden del manifiesto y del consecutivo de folios. */
    @Transactional
    public PreparationDto reorder(Long id, OrderRequest req) {
        ManifestPreparation p = lockOpen(id, req.version());
        Map<Long, Integer> pos = new HashMap<>();
        for (Long rowId : req.rowIds()) pos.put(rowId, pos.size() + 1);
        Set<Long> current = p.getRows().stream().map(PreparationRow::getId).collect(Collectors.toSet());
        if (pos.size() != req.rowIds().size() || !pos.keySet().equals(current)) {
            throw ApiException.badRequest("INVALID_ORDER", "El orden debe incluir todas las guías de la preparación, sin repetir.");
        }
        p.getRows().forEach(r -> r.setPosition(pos.get(r.getId())));
        return saved(p);
    }

    /** Cambia la ruta de toda la preparación. Si el archivo ya tiene otra preparación abierta en esa ruta, se juntan. */
    @Transactional
    public PreparationDto changeRoute(Long id, RouteRequest req) {
        ManifestPreparation p = lockForMove(id, req.version());
        return move(p, List.copyOf(p.getRows()), req);
    }

    /** Pasa UNA guía propuesta a la preparación de otra ruta del mismo archivo (la crea si no existe). */
    @Transactional
    public PreparationDto changeRowRoute(Long id, Long rowId, RouteRequest req) {
        ManifestPreparation p = lockForMove(id, req.version());
        return move(p, List.of(row(p, rowId)), req);
    }

    private ManifestPreparation lockForMove(Long id, Long version) {
        ManifestPreparation seen = visible(preparations.findById(id).orElse(null));
        batches.lockById(seen.getBatch().getId());
        return lockOpen(id, version);
    }

    private PreparationDto move(ManifestPreparation p, List<PreparationRow> rows, RouteRequest req) {
        ShippingRoute to = routes.requireActive(req.shippingRouteId());
        ShippingRoute from = p.getShippingRoute();
        if (from != null && from.getId().equals(to.getId())) throw ApiException.business("NO_CHANGES", "Ya está en la ruta " + to.getCode() + ".");
        String reason = Text.trimToNull(req.reason());
        if (from != null) {
            CurrentUser.require(Permission.ROUTES_REASSIGN);
            if (reason == null) throw ApiException.badRequest("ROUTE_REASON_REQUIRED", "Indica el motivo del cambio de ruta de embarque.");
        }
        ManifestPreparation target = openOf(p.getBatch().getId()).stream()
                .filter(x -> !x.getId().equals(p.getId()) && Objects.equals(routeId(x.getShippingRoute()), to.getId())).findFirst()
                .map(x -> preparations.lockById(x.getId()).orElseThrow()).orElse(null);
        boolean all = rows.size() == p.getRows().size();
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("number", p.number());
        meta.put("from", from == null ? "Sin ruta" : from.label());
        meta.put("to", to.label());
        meta.put("reason", reason == null ? "" : reason);
        meta.put("guides", rows.stream().map(r -> r.getData().clientName()).toList());
        audit.record("PREPARATION_ROUTE_CHANGED", "MANIFEST_PREPARATION", p.getId(), meta);
        if (all && target == null) {
            p.setShippingRoute(to);
            if (reason != null) p.setRouteChangeReason(reason);
            return saved(p);
        }
        if (all) {
            // Los avisos del archivo (y los bultos por reasignar) siguen a las guías.
            List<IgnoredRow> notes = new ArrayList<>(target.getIgnoredRows() == null ? List.of() : target.getIgnoredRows());
            if (p.getIgnoredRows() != null) p.getIgnoredRows().stream().filter(x -> !notes.contains(x)).forEach(notes::add);
            target.setIgnoredRows(notes);
        }
        if (target == null) {
            target = new ManifestPreparation();
            target.setBatch(p.getBatch());
            target.setSender(p.getSender());
            target.setShippingRoute(to);
            target.setFileRoute(p.getFileRoute());
            target.setDefaultDestination(p.getDefaultDestination());
            target.setServiceType(p.getServiceType());
            target.setKeepLpn(p.isKeepLpn());
            target.setNotesFromFile(p.isNotesFromFile());
            create(target);
        }
        for (PreparationRow r : rows) {
            PreparationRow copy = new PreparationRow();
            copy.setRequestId(r.getRequestId());
            copy.setSource(r.getSource());
            copy.setIncluded(r.isIncluded());
            copy.setRecipientId(r.getRecipientId());
            copy.setData(reason == null ? r.getData() : r.getData().withRouteReason(reason));
            copy.setOrigin(r.getOrigin());
            p.getRows().remove(r);
            addRow(target, copy);
        }
        renumber(p);
        touch(target);
        preparations.saveAndFlush(target);
        if (!all) return saved(p);
        p.setStatus(Status.CANCELADA);
        p.setCancelReason("Sus guías pasaron a " + target.number() + " (ruta " + to.getCode() + ").");
        touch(p);
        preparations.saveAndFlush(p);
        return toDto(target);
    }

    @Transactional
    public PreparationDto cancel(Long id, CancelRequest req) {
        ManifestPreparation p = lockOpen(id, req.version());
        p.setStatus(Status.CANCELADA);
        p.setCancelReason(req.reason().trim());
        audit.record("PREPARATION_CANCELLED", "MANIFEST_PREPARATION", p.getId(), Map.of("number", p.number(), "reason", req.reason().trim()));
        return saved(p);
    }

    // ───────────────────────── Confirmar ─────────────────────────

    /**
     * Genera las guías en UNA transacción: o se generan todas (con folio y dentro del manifiesto de su ruta) o ninguna, y
     * en ese caso no se gasta ningún folio. Repetir la solicitud (doble clic, reintento) devuelve el mismo resultado.
     */
    @Transactional
    public PreparationDto confirm(Long id, ConfirmRequest req) {
        SalterPrincipal user = CurrentUser.get();
        ManifestPreparation p = lockVisible(id);
        if (p.getStatus() == Status.CONFIRMADA) return toDto(p);
        requireOpen(p, req.version());
        if (req.assignFolios() && !user.has(Permission.GUIDES_CONFIRM)) {
            throw ApiException.forbidden("No tienes permiso para confirmar guías: puedes enviarlas al manifiesto como provisionales.");
        }
        if (p.getShippingRoute() == null) throw ApiException.business("ROUTE_REQUIRED", "Selecciona la ruta de embarque antes de generar las guías.");
        List<PreparationRow> rows = p.getRows().stream().filter(PreparationRow::isIncluded).toList();
        if (rows.isEmpty()) throw ApiException.business("EMPTY_PREPARATION", "No hay guías seleccionadas.");
        long loose = p.getIgnoredRows() == null ? 0 : p.getIgnoredRows().stream().filter(IgnoredRow::reupload).mapToLong(x -> x.lpns().size()).sum();
        if (loose > 0) {
            throw ApiException.business("REUPLOAD_REQUIRED", "Hay " + loose + " bulto(s) sin cliente por una lectura anterior del archivo. Vuelve a subir «"
                    + p.getBatch().getFileName() + "» para asignarlos; lo que ya editaste se conserva.");
        }
        Map<Long, List<String>> issues = issues(p);
        List<String> problems = rows.stream().filter(r -> !issues.get(r.getId()).isEmpty())
                .map(r -> r.getData().clientName() + ": " + String.join(" ", issues.get(r.getId()))).toList();
        if (!problems.isEmpty()) {
            throw ApiException.business("PREPARATION_INCOMPLETE", "Corrige antes de generar: " + problems.stream().limit(3).collect(Collectors.joining(" · "))
                    + (problems.size() > 3 ? " · y " + (problems.size() - 3) + " más." : "")).with("problems", problems);
        }
        List<Guide> created = new ArrayList<>();
        Manifest manifest = null;
        for (PreparationRow r : rows) {
            try {
                Guide g = importer.createGuide(p.getSender().getId(), p.getBatch().getId(), toGroup(p, r), p.getServiceType(), r.getSource() == Source.EXCEL, true);
                manifest = guideService.makeProvisional(g, null).orElseThrow();
                r.setGuideId(g.getId());
                r.setRecipientId(g.getRecipient() == null ? r.getRecipientId() : g.getRecipient().getId());
                created.add(g);
            } catch (ApiException e) {
                throw ApiException.business(e.getCode(), r.getData().clientName() + ": " + e.getMessage() + " No se generó ninguna guía.");
            }
        }
        if (req.assignFolios()) created.forEach(guideService::confirmFromManifest);
        p.setStatus(Status.CONFIRMADA);
        p.setManifest(manifest);
        // Las observaciones capturadas al preparar siguen en el manifiesto.
        if (p.getNotes() != null) manifest.setNotes(Text.truncate(Text.join(manifest.getNotes(), p.getNotes()), 1000));
        p.setConfirmedBy(users.getReferenceById(user.userId()));
        p.setConfirmedAt(clock.instant());
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("number", p.number());
        meta.put("manifest", manifest.getNumber());
        meta.put("guides", created.size());
        meta.put("foliosAssigned", req.assignFolios());
        audit.record("PREPARATION_CONFIRMED", "MANIFEST_PREPARATION", p.getId(), meta);
        return saved(p);
    }

    private static CommitGroup toGroup(ManifestPreparation p, PreparationRow r) {
        Data d = r.getData();
        String fileNotes = p.isNotesFromFile() && r.getOrigin() != null ? r.getOrigin().fileNotes() : null;
        return new CommitGroup(r.getRequestId().toString(), true, r.getRecipientId(), d.clientName(), d.address(), d.orders(), d.route(),
                d.subRoute(), d.destinationCode() != null ? d.destinationCode() : p.getDefaultDestination(), p.getShippingRoute().getId(),
                d.routeChangeReason() != null ? d.routeChangeReason() : p.getRouteChangeReason(),
                d.items().stream().map(i -> new CommitItem(i.type(), i.quantity())).toList(),
                p.isKeepLpn() ? d.packages() : null, Text.truncate(Text.trimToNull(Text.join(d.notes(), fileNotes)), 1000), d.allowDuplicateOrder(), d.branchOfId());
    }

    // ───────────────────────── Internos ─────────────────────────

    private ManifestPreparation visible(ManifestPreparation p) {
        SalterPrincipal u = CurrentUser.get();
        // 404 para no revelar preparaciones de otros remitentes.
        if (p == null || (u.restrictedToSender() && !p.getSender().getId().equals(u.senderId()))) throw ApiException.notFound("Preparación");
        return p;
    }

    private ManifestPreparation lockVisible(Long id) {
        return visible(preparations.lockById(id).orElse(null));
    }

    private ManifestPreparation lockOpen(Long id, Long version) {
        ManifestPreparation p = lockVisible(id);
        requireOpen(p, version);
        return p;
    }

    private static void requireOpen(ManifestPreparation p, Long version) {
        if (p.getStatus() != Status.EN_PREPARACION) {
            throw ApiException.business("NOT_OPEN", p.number() + " ya no está en preparación.");
        }
        if (version == null || version != p.getVersion()) {
            throw ApiException.conflict("CONCURRENT_MODIFICATION", (p.getUpdatedBy() == null ? "Otra persona" : p.getUpdatedBy().getFullName())
                    + " modificó esta preparación. Se cargará la versión más reciente para no sobrescribirla.").with("currentVersion", p.getVersion());
        }
    }

    private List<ManifestPreparation> openOf(Long batchId) {
        return preparations.findByBatchIdOrderById(batchId).stream().filter(x -> x.getStatus() == Status.EN_PREPARACION).toList();
    }

    private void touch(ManifestPreparation p) {
        p.setVersion(p.getVersion() + 1);
        p.setUpdatedAt(clock.instant());
        p.setUpdatedBy(users.findById(CurrentUser.get().userId()).orElseThrow());
    }

    private PreparationDto saved(ManifestPreparation p) {
        touch(p);
        preparations.saveAndFlush(p);
        p.getRows().sort((a, b) -> a.getPosition() - b.getPosition());
        return toDto(p);
    }

    private static PreparationRow row(ManifestPreparation p, Long rowId) {
        return p.getRows().stream().filter(r -> r.getId().equals(rowId)).findFirst()
                .orElseThrow(() -> ApiException.notFound("Guía en la preparación"));
    }

    private static void addRow(ManifestPreparation p, PreparationRow row) {
        row.setPreparation(p);
        row.setPosition(p.getRows().stream().mapToInt(PreparationRow::getPosition).max().orElse(0) + 1);
        p.getRows().add(row);
    }

    private static void renumber(ManifestPreparation p) {
        int i = 1;
        for (PreparationRow r : p.getRows()) r.setPosition(i++);
    }

    private void apply(ManifestPreparation p, PreparationRow row, RowRequest req) {
        Long catalogId = req.recipientId() != null ? req.recipientId() : req.branchOfId();
        if (catalogId != null) {
            Recipient r = recipientService.requireAccessible(catalogId);
            if (!r.getSender().getId().equals(p.getSender().getId())) {
                throw ApiException.business("RECIPIENT_SENDER_MISMATCH", "El cliente no pertenece al remitente de la preparación.");
            }
            if (!r.isActive()) throw ApiException.business("RECIPIENT_INACTIVE", "El cliente está dado de baja.");
        }
        if (req.included() != null) row.setIncluded(req.included());
        row.setRecipientId(req.recipientId());
        Data old = row.getData();
        String dest = Text.trimToNull(req.destinationCode());
        row.setData(new Data(req.clientName().trim(), req.address(), Text.trimToNull(req.orders()), Text.trimToNull(req.route()),
                RecipientDtos.normalizeSubRoute(req.subRoute()), dest == null ? null : dest.toUpperCase(),
                req.items() == null ? List.of() : req.items().stream().map(i -> new Item(i.type().trim(), i.quantity())).toList(),
                old == null ? List.of() : old.packages(), Text.trimToNull(req.notes()), req.allowDuplicateOrder(),
                old == null ? null : old.routeChangeReason(), req.recipientId() == null ? req.branchOfId() : null));
    }

    private static void requireCompleteManual(PreparationRow row) {
        Data d = row.getData();
        if (d.items().isEmpty() || d.items().stream().anyMatch(i -> i.quantity() == null)) {
            throw ApiException.badRequest("ITEMS_REQUIRED", "Agrega al menos un tipo de bulto con su cantidad.");
        }
        AddressDto a = d.address();
        if (row.getRecipientId() == null && (a == null || Text.trimToNull(a.street()) == null || Text.trimToNull(a.city()) == null)) {
            throw ApiException.badRequest("ADDRESS_REQUIRED", "Indica la calle y la ciudad de entrega de la sucursal.");
        }
    }

    /** Lo que impide generar cada guía incluida: datos faltantes, pedidos ya usados o guía ya generada. */
    private Map<Long, List<String>> issues(ManifestPreparation p) {
        Map<Long, List<String>> out = new HashMap<>();
        p.getRows().forEach(r -> out.put(r.getId(), new ArrayList<>()));
        if (p.getStatus() != Status.EN_PREPARACION || p.getRows().isEmpty()) return out;
        Map<UUID, String> generated = new HashMap<>();
        jdbc.query("select client_request_id, coalesce(folio, 'BORRADOR-' || id) ref from guides where status <> 'CANCELADA' and client_request_id in (:ids)",
                new MapSqlParameterSource("ids", p.getRows().stream().map(PreparationRow::getRequestId).toList()),
                rs -> { generated.put(rs.getObject(1, UUID.class), rs.getString(2)); });
        Set<String> all = p.getRows().stream().flatMap(r -> GuideService.orderNumbers(r.getData().orders()).stream()).collect(Collectors.toSet());
        Map<String, String> used = usedOrders(p.getSender().getId(), all);
        Map<String, String> inPreparation = new HashMap<>();
        boolean needsDestination = p.getDefaultDestination() == null && guideService.requiredFields().contains("destinationCode");
        for (PreparationRow r : p.getRows()) {
            List<String> i = out.get(r.getId());
            Data d = r.getData();
            if (generated.containsKey(r.getRequestId())) i.add("Ya se generó con este archivo (" + generated.get(r.getRequestId()) + ").");
            if (d.items().isEmpty()) i.add("Falta agregar los bultos.");
            else if (d.items().stream().anyMatch(x -> x.quantity() == null || x.quantity() < 1)) i.add("Falta la cantidad de un tipo de bulto.");
            if (needsDestination && d.destinationCode() == null) i.add("Falta la plaza de destino.");
            if (r.getSource() == Source.EXCEL && r.getRecipientId() == null && Text.trimToNull(d.orders()) == null
                    && (d.address() == null || Text.trimToNull(d.address().street()) == null)) {
                i.add("No trae pedido ni domicilio: puede ser la segunda línea del nombre de otro cliente. Vuelve a subir el archivo para corregirlo, o elige el cliente.");
            }
            if (generated.containsKey(r.getRequestId()) || d.allowDuplicateOrder()) continue;
            for (String o : GuideService.orderNumbers(d.orders())) {
                if (used.containsKey(o)) i.add("El pedido " + o + " ya está en la guía " + used.get(o) + ".");
                else if (r.isIncluded()) {
                    String other = inPreparation.putIfAbsent(o, d.clientName());
                    if (other != null) i.add("El pedido " + o + " se repite en otra guía de esta preparación (" + other + ").");
                }
            }
        }
        return out;
    }

    /** Pedido → guía vigente del remitente que ya lo tiene (una sola consulta para toda la preparación). */
    private Map<String, String> usedOrders(Long senderId, Collection<String> orders) {
        Map<String, String> used = new HashMap<>();
        if (orders.isEmpty()) return used;
        jdbc.query("""
                select o.num, min(coalesce(g.folio, 'BORRADOR-' || g.id)) ref
                from guides g cross join lateral regexp_split_to_table(upper(g.order_reference), '[^A-Z0-9-]+') as o(num)
                where g.sender_id = :s and g.status <> 'CANCELADA' and g.order_reference is not null and o.num in (:orders)
                group by o.num""", new MapSqlParameterSource("s", senderId).addValue("orders", orders),
                rs -> { used.put(rs.getString(1), rs.getString(2)); });
        return used;
    }

    private static Totals totals(ManifestPreparation p, int batchOriginal) {
        int[] orig = new int[3], excel = new int[3], manual = new int[3];
        Set<String> clients = new HashSet<>();
        Map<String, Integer> types = new LinkedHashMap<>();
        int excluded = 0;
        for (PreparationRow r : p.getRows()) {
            if (r.getOrigin() != null) add(orig, r.getOrigin().orders().size(), r.getOrigin().pieces());
            if (!r.isIncluded()) {
                excluded++;
                continue;
            }
            Data d = r.getData();
            add(r.getSource() == Source.MANUAL ? manual : excel, GuideService.orderNumbers(d.orders()).size(), d.pieces());
            clients.add(Text.normalize(d.clientName()));
            for (Item i : d.items()) if (i.quantity() != null) types.merge(i.type(), i.quantity(), Integer::sum);
        }
        Count e = new Count(excel[0], excel[1], excel[2]), m = new Count(manual[0], manual[1], manual[2]);
        return new Totals(new Count(orig[0], orig[1], orig[2]), e, m,
                new Count(e.guides() + m.guides(), e.orders() + m.orders(), e.pieces() + m.pieces()), clients.size(), excluded,
                types.entrySet().stream().map(t -> new TypeCount(t.getKey(), t.getValue())).toList(), batchOriginal);
    }

    private static void add(int[] c, int orders, int pieces) {
        c[0]++;
        c[1] += orders;
        c[2] += pieces;
    }

    private PreparationDto toDto(ManifestPreparation p) {
        SalterPrincipal u = CurrentUser.get();
        List<ManifestPreparation> family = preparations.findByBatchIdOrderById(p.getBatch().getId()).stream()
                .filter(x -> x.getStatus() != Status.CANCELADA || x.getId().equals(p.getId())).toList();
        Set<Long> ids = new HashSet<>();
        for (PreparationRow r : p.getRows()) {
            if (r.getRecipientId() != null) ids.add(r.getRecipientId());
            if (r.getOrigin() != null) ids.addAll(r.getOrigin().suggestionIds());
        }
        Map<Long, RecipientDto> catalog = new HashMap<>();
        recipients.findAllById(ids).forEach(r -> catalog.put(r.getId(), RecipientDto.of(r)));
        Map<Long, String> folios = new HashMap<>();
        List<Long> guideIds = p.getRows().stream().map(PreparationRow::getGuideId).filter(Objects::nonNull).toList();
        if (!guideIds.isEmpty()) {
            jdbc.query("select id, folio from guides where id in (:ids)", new MapSqlParameterSource("ids", guideIds),
                    rs -> { folios.put(rs.getLong(1), rs.getString(2)); });
        }
        Map<Long, List<String>> issues = issues(p);
        Map<String, Integer> branchSeen = new HashMap<>();
        List<RowDto> rows = new ArrayList<>();
        for (PreparationRow r : p.getRows()) {
            Data d = r.getData();
            Origin o = r.getOrigin();
            List<String> warnings = new ArrayList<>(o == null ? List.of() : o.warnings());
            if (r.isIncluded()) {
                String branch = r.getRecipientId() != null ? "#" + r.getRecipientId()
                        : Text.normalize(d.clientName()) + "|" + (d.address() == null ? "" : AddressKeys.of(Text.join(d.address().street(), d.address().zip())));
                Integer same = branchSeen.putIfAbsent(branch, r.getPosition());
                if (same != null) warnings.add("Es la misma sucursal que la guía " + same + " de la lista: si va junto, agrega sus pedidos a esa guía.");
            }
            rows.add(new RowDto(r.getId(), r.getRequestId(), r.getPosition(), r.getSource(), r.isIncluded(), r.getRecipientId(),
                    r.getRecipientId() == null ? null : catalog.get(r.getRecipientId()), d.clientName(), d.address(), d.orders(), d.route(),
                    d.subRoute(), d.destinationCode(), d.items(), d.packages(), d.notes(), d.allowDuplicateOrder(), o,
                    o == null ? List.of() : o.suggestionIds().stream().map(catalog::get).filter(Objects::nonNull).toList(),
                    issues.get(r.getId()), warnings, r.getGuideId(), r.getGuideId() == null ? null : folios.get(r.getGuideId()), d.branchOfId()));
        }
        int batchOriginal = family.stream().flatMap(x -> x.getRows().stream()).filter(r -> r.getOrigin() != null).mapToInt(r -> r.getOrigin().pieces()).sum();
        GuideImportBatch b = p.getBatch();
        return new PreparationDto(p.getId(), p.number(), b.getId(), new Ref(p.getSender().getId(), p.getSender().getName()), routeRef(p.getShippingRoute()),
                p.getSender().getDefaultShippingRoute() == null ? null : p.getSender().getDefaultShippingRoute().getId(), p.getRouteChangeReason(),
                p.getStatus(), b.getFileName(), b.getLoadCode(), p.getFileRoute(), b.getDeclaredPackages(), p.getNotes(), p.getDefaultDestination(),
                p.getServiceType(), p.isKeepLpn(), p.isNotesFromFile(), p.getIgnoredRows() == null ? List.of() : p.getIgnoredRows(),
                manifestRef(p.getManifest()), p.getCancelReason(), userRef(p.getCreatedBy()), p.getCreatedAt(), userRef(p.getUpdatedBy()),
                p.getUpdatedAt(), userRef(p.getConfirmedBy()), p.getConfirmedAt(), p.getVersion(), rows, totals(p, batchOriginal),
                family.stream().map(PreparationService::sibling).toList(),
                p.getStatus() == Status.EN_PREPARACION && u.has(Permission.GUIDES_CREATE), u.has(Permission.GUIDES_CONFIRM));
    }

    private static Sibling sibling(ManifestPreparation p) {
        Totals t = totals(p, 0);
        return new Sibling(p.getId(), p.number(), routeRef(p.getShippingRoute()), p.getStatus(), t.total().guides(), t.total().pieces());
    }

    private static Long routeId(ShippingRoute r) {
        return r == null ? null : r.getId();
    }

    private static Ref routeRef(ShippingRoute r) {
        return r == null ? null : new Ref(r.getId(), r.label());
    }

    private static Ref manifestRef(Manifest m) {
        return m == null ? null : new Ref(m.getId(), m.getNumber());
    }

    private static Ref userRef(User u) {
        return u == null ? null : new Ref(u.getId(), u.getFullName());
    }
}
