package mx.salter.api.guide;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import mx.salter.api.common.AddressDto;
import mx.salter.api.common.AddressKeys;
import mx.salter.api.common.ApiException;
import mx.salter.api.common.Text;
import mx.salter.api.recipient.Recipient;
import mx.salter.api.recipient.RecipientDtos;
import mx.salter.api.recipient.RecipientDtos.RecipientDto;
import mx.salter.api.recipient.RecipientRepository;
import mx.salter.api.security.CurrentUser;
import mx.salter.api.security.SalterPrincipal;
import mx.salter.api.sender.Sender;
import mx.salter.api.sender.SenderService;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

/**
 * Genera guías a partir del reporte de carga del cliente (ej. "74f.xlsx"): columnas «Nombre de cliente», «Pedido»,
 * «Dirección», «LPN», «Tipo LPN», «Carga» y «Ruta». Cada LPN es un bulto; las filas sin nombre continúan al cliente
 * anterior y la dirección puede venir partida en dos filas. Se agrupa por cliente: una guía por cliente con sus pedidos.
 */
@Service
public class GuideImportService {
    private static final int MAX_BYTES = 10 * 1024 * 1024;
    private static final int MAX_ROWS = 20_000;
    private static final Pattern TOTAL = Pattern.compile("total de bultos\\D*(\\d+)");
    private static final Pattern ZIP = Pattern.compile("^\\d{5}$");

    private final SenderService senders;
    private final RecipientRepository recipients;
    private final GuideRepository guides;
    private final GuideService guideService;
    private final mx.salter.api.recipient.RecipientService recipientService;
    private final GuideImportBatchRepository batches;
    private final GuidePackageRepository packageRepo;
    private final mx.salter.api.manifest.ManifestGuideRepository manifestGuides;
    private final mx.salter.api.audit.AuditService audit;
    private final org.springframework.transaction.support.TransactionTemplate tx;

    public GuideImportService(SenderService senders, RecipientRepository recipients, GuideRepository guides, GuideService guideService,
                              mx.salter.api.recipient.RecipientService recipientService, GuideImportBatchRepository batches,
                              GuidePackageRepository packageRepo, mx.salter.api.audit.AuditService audit,
                              org.springframework.transaction.PlatformTransactionManager txManager,
                              mx.salter.api.manifest.ManifestGuideRepository manifestGuides) {
        this.manifestGuides = manifestGuides;
        this.senders = senders;
        this.recipients = recipients;
        this.guides = guides;
        this.guideService = guideService;
        this.recipientService = recipientService;
        this.batches = batches;
        this.packageRepo = packageRepo;
        this.audit = audit;
        this.tx = new org.springframework.transaction.support.TransactionTemplate(txManager);
        this.tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public record TypeCount(String name, int quantity) {}

    /** Bulto del reporte: LPN, tipo y pedido (se conserva la relación original). */
    public record PackageLine(String lpn, String type, String order) {}

    public record ImportGroup(String requestId, String clientName, List<String> orders, String addressText, AddressDto address,
                              int packages, List<TypeCount> types, List<String> lpns, String route, String notes,
                              String matchType, RecipientDto recipient, List<RecipientDto> suggestions,
                              Long existingGuideId, String existingFolio, List<String> duplicateOrders,
                              List<PackageLine> packageLines, String suggestedSubRoute,
                              /** Sucursal: mismo cliente con otra dirección de entrega en el archivo (1..branchCount); null si sólo hay una. */
                              Integer branch, int branchCount,
                              /** Dudas para validación humana (direcciones parecidas, sin dirección, distinta al catálogo). */
                              List<String> warnings) {}

    /** Renglón del archivo que NO se tomó como cliente (firma del chofer, cierre, etc.), para que el usuario lo verifique. */
    public record IgnoredRow(int row, String text, String reason,
                             /** Bultos que venían en ese renglón y aún no tienen cliente. */
                             List<String> lpns,
                             /** Preparación corregida sin tener el archivo: hay que volver a subirlo para reasignar los {@code lpns}. */
                             boolean reupload) {
        public IgnoredRow(int row, String text, String reason) {
            this(row, text, reason, List.of(), false);
        }
    }

    public record ImportPreview(String fileName, Long senderId, String senderName, String load, String route,
                                Integer declaredPackages, int totalPackages, String defaultDestination, List<ImportGroup> groups,
                                /** Identificador del archivo (carga o huella): agrupa las guías en un lote y evita duplicados. */
                                String fileKey, Long defaultShippingRouteId, List<IgnoredRow> ignoredRows) {}

    // ─────────── Confirmación masiva ───────────

    public record CommitItem(
            @jakarta.validation.constraints.NotBlank(message = "Indica el tipo de bulto") @jakarta.validation.constraints.Size(max = 60) String type,
            @jakarta.validation.constraints.NotNull @jakarta.validation.constraints.Min(value = 1, message = "La cantidad debe ser al menos 1")
            @jakarta.validation.constraints.Max(9999) Integer quantity) {}

    public record CommitPackage(@jakarta.validation.constraints.Size(max = 60) String lpn,
                                @jakarta.validation.constraints.Size(max = 60) String type,
                                @jakarta.validation.constraints.Size(max = 40) String order) {}

    /** Renglón revisado (y posiblemente corregido) por el usuario en la previsualización. */
    public record CommitGroup(
            @jakarta.validation.constraints.NotBlank String requestId,
            boolean include,
            Long recipientId,
            @jakarta.validation.constraints.NotBlank(message = "Falta el nombre del cliente") @jakarta.validation.constraints.Size(max = 120) String clientName,
            @jakarta.validation.Valid AddressDto address,
            @jakarta.validation.constraints.Size(max = 500) String orders,
            @jakarta.validation.constraints.Size(max = 20) String route,
            @jakarta.validation.constraints.Size(max = 20) String subRoute,
            @jakarta.validation.constraints.Pattern(regexp = "^([A-Za-z]{2,5})?$", message = "Destino: 2 a 5 letras") String destinationCode,
            Long shippingRouteId,
            @jakarta.validation.constraints.Size(max = 500) String routeChangeReason,
            @jakarta.validation.constraints.Size(max = 50) List<@jakarta.validation.Valid CommitItem> items,
            @jakarta.validation.constraints.Size(max = 2000) List<@jakarta.validation.Valid CommitPackage> packages,
            @jakarta.validation.constraints.Size(max = 1000) String notes,
            boolean allowDuplicateOrder,
            /** Sin {@code recipientId}: cliente del catálogo al que pertenece la sucursal nueva. */
            Long branchOfId) {}

    public record CommitRequest(
            Long senderId,
            @jakarta.validation.constraints.NotBlank @jakarta.validation.constraints.Size(max = 80) String fileKey,
            @jakarta.validation.constraints.Size(max = 200) String fileName,
            @jakarta.validation.constraints.Size(max = 60) String load,
            Integer declaredPackages,
            boolean confirm,
            @jakarta.validation.constraints.NotEmpty @jakarta.validation.constraints.Size(max = 2000) List<@jakarta.validation.Valid CommitGroup> groups) {}

    /** CREATED, SKIPPED_EXISTING (ya generada con este archivo), SKIPPED_DUPLICATE (pedido en otra guía), EXCLUDED, REJECTED. */
    public record CommitRowResult(String requestId, String clientName, String outcome, String message, Long guideId, String folio,
                                  int pieces, String warning) {}

    /** Manifiesto en preparación donde quedaron las guías provisionales de la importación. */
    public record ManifestTarget(Long id, String number, String route, int provisionalGuides) {}

    public record CommitResult(Long batchId, int created, int skipped, int excluded, int rejected, Integer declaredPackages,
                               int committedPieces, int excludedPieces, List<CommitRowResult> rows,
                               /** Con «confirmar»: las guías quedan PROVISIONALES (sin folio) en estos manifiestos hasta cerrarlos. */
                               List<ManifestTarget> manifests) {}

    public record DiscardResult(Long batchId, int discarded) {}

    /** Bloque del reporte: un cliente con un pedido y sus bultos. */
    private static final class Block {
        String name;
        final String order;
        final StringBuilder address = new StringBuilder();
        final String load;
        final String route;
        final int row;
        final List<String[]> packages = new ArrayList<>(); // {lpn, tipo}

        Block(int row, String name, String order, String address, String load, String route) {
            this.row = row;
            this.name = name;
            this.order = order;
            this.address.append(address);
            this.load = load;
            this.route = route;
        }
    }

    @Transactional(readOnly = true)
    public ImportPreview preview(MultipartFile file, Long senderId) {
        if (file == null || file.isEmpty()) throw ApiException.badRequest("EMPTY_FILE", "El archivo está vacío.");
        if (file.getSize() > MAX_BYTES) throw ApiException.badRequest("FILE_TOO_LARGE", "El archivo supera 10 MB.");
        byte[] data;
        try {
            data = file.getBytes();
        } catch (IOException e) {
            throw ApiException.badRequest("INVALID_FILE", "No se pudo leer el archivo.");
        }
        Sender sender = senders.requireAccessible(senderId);
        Parsed parsed = parse(data);
        if (parsed.blocks.isEmpty()) {
            throw ApiException.badRequest("NO_PACKAGES", "El archivo no tiene bultos (columna «LPN») para generar guías.");
        }

        // Agrupa por cliente Y dirección de entrega: una guía por sucursal con todos sus pedidos y bultos.
        // (Misma razón social con otra dirección = otra sucursal = otra guía.)
        Map<String, Map<String, List<Block>>> byName = new LinkedHashMap<>();
        for (Block b : parsed.blocks) {
            byName.computeIfAbsent(key(b.name), k -> new LinkedHashMap<>())
                    .computeIfAbsent(AddressKeys.of(b.address.toString()), k -> new ArrayList<>()).add(b);
        }
        byName.values().forEach(GuideImportService::placeWithoutAddress);
        Map<String, List<Block>> byClient = new LinkedHashMap<>();
        Map<String, int[]> branchOf = new HashMap<>(); // clave del grupo → {número de sucursal, total}
        for (Map.Entry<String, Map<String, List<Block>>> n : byName.entrySet()) {
            int i = 0, total = n.getValue().size();
            for (Map.Entry<String, List<Block>> br : n.getValue().entrySet()) {
                i++;
                // La clave SIEMPRE incluye la dirección: dos sucursales nunca comparten identificador, aunque lleguen
                // en archivos distintos de la misma carga.
                String groupKey = n.getKey() + "|" + br.getKey();
                byClient.put(groupKey, br.getValue());
                branchOf.put(groupKey, new int[] {i, total});
            }
        }

        List<Recipient> catalog = recipients.findBySenderIdAndActiveTrue(sender.getId());
        Map<String, List<Recipient>> exact = new HashMap<>();
        Map<String, List<Recipient>> words = new HashMap<>();
        for (Recipient r : catalog) {
            exact.computeIfAbsent(key(r.fullName()), k -> new ArrayList<>()).add(r);
            words.computeIfAbsent(wordsKey(r.fullName()), k -> new ArrayList<>()).add(r);
        }

        String fileKey = parsed.load != null ? parsed.load : sha(data);
        java.util.Set<Long> usedRecipients = new java.util.HashSet<>();
        List<ImportGroup> groups = new ArrayList<>();
        Map<String, Integer> destinations = new HashMap<>();
        for (Map.Entry<String, List<Block>> e : byClient.entrySet()) {
            List<Block> blocks = e.getValue();
            Block first = blocks.get(0);
            List<String> orders = blocks.stream().map(b -> b.order).filter(o -> o != null && !o.isBlank()).distinct().toList();
            List<String> lpns = new ArrayList<>();
            List<PackageLine> lines = new ArrayList<>();
            Map<String, Integer> types = new LinkedHashMap<>();
            for (Block b : blocks) {
                for (String[] pk : b.packages) {
                    if (pk[0] != null) lpns.add(pk[0]);
                    String type = pk[1] == null || pk[1].isBlank() ? "Bulto" : capitalize(pk[1]);
                    types.merge(type, 1, Integer::sum);
                    lines.add(new PackageLine(pk[0], type, b.order));
                }
            }
            int count = blocks.stream().mapToInt(b -> b.packages.size()).sum();
            String addressText = first.address.toString().replaceAll("\\s+", " ").trim();

            int[] br = branchOf.get(e.getKey());
            boolean multiBranch = br[1] > 1;
            AddressDto parsedAddress = parseAddress(addressText);
            List<Recipient> sameName = new ArrayList<>();
            Recipient match = pickBranch(exact.getOrDefault(key(first.name), List.of()), parsedAddress, multiBranch, sameName);
            String how = match != null ? "EXACT" : null;
            if (match == null) {
                match = pickBranch(words.getOrDefault(wordsKey(first.name), List.of()), parsedAddress, multiBranch, sameName);
                if (match != null) how = "WORDS";
            }
            if (match == null && sameName.isEmpty()) {
                // Mismo cliente con el nombre escrito distinto (ej. "JIMENEZ AMAYA MARGARITOREFACCIONARIA JIMENEZ"):
                // comparte 2+ palabras del nombre Y el mismo C.P. con UN solo cliente del catálogo.
                match = probable(first.name, parsedAddress.zip(), catalog);
                if (match != null) how = "PROBABLE";
            }
            List<String> warnings = new ArrayList<>();
            if (parsed.atm && blocks.stream().noneMatch(b -> ReportRows.isOrder(b.order, true))) {
                warnings.add(orders.isEmpty() ? "El archivo no trae número de pedido para este cliente: verifícalo."
                        : "«" + Text.truncate(String.join(", ", orders), 60) + "» no parece un número de pedido de este reporte: verifícalo.");
            }
            // Dos sucursales del archivo no pueden ser el mismo registro del catálogo.
            if (match != null && !usedRecipients.add(match.getId()) && multiBranch) {
                sameName.add(match);
                match = null;
                how = null;
            }
            if (addressText.isEmpty()) {
                warnings.add(multiBranch ? "Sin dirección en el archivo y el cliente tiene varias sucursales: indica a cuál corresponde."
                        : "El archivo no trae dirección para este cliente.");
            }
            if (multiBranch) {
                for (Map.Entry<String, List<Block>> o : byClient.entrySet()) {
                    if (o.getKey().equals(e.getKey()) || !key(o.getValue().get(0).name).equals(key(first.name))) continue;
                    String other = o.getValue().get(0).address.toString().replaceAll("\\s+", " ").trim();
                    if (AddressKeys.ambiguous(addressText, other)) {
                        warnings.add("Dirección muy parecida a la de otra sucursal del archivo (" + Text.truncate(other, 90)
                                + "). Se dejaron separadas: verifica si es la misma.");
                    }
                }
            }
            if (match != null && match.getAddress() != null
                    && AddressKeys.differentStreet(parsedAddress.street(), match.getAddress().getStreet())) {
                warnings.add("La calle del archivo no coincide con la del catálogo (" + match.getAddress().getStreet()
                        + "). La guía usará la del catálogo; si es otra sucursal elige «Cliente nuevo».");
            }
            // Sucursal sin dirección coincidente en el catálogo: se ofrecen las del mismo nombre (o se da de alta como nueva).
            List<RecipientDto> suggestions = match != null ? List.of()
                    : !sameName.isEmpty() ? sameName.stream().distinct().limit(5).map(RecipientDto::of).toList()
                    : suggest(first.name, catalog);
            String route = first.route != null ? first.route : parsed.route;
            // Cliente nuevo: subruta que tienen TODOS los clientes del catálogo del mismo municipio y ruta (ej. Jiutepec, 74 → CVA-04).
            String suggestedSubRoute = match != null ? null : subRouteByCity(parsedAddress.city(), route, catalog);
            String plazaSource = match != null ? match.getSubRoute() : suggestedSubRoute;
            if (plazaSource != null) {
                String dest = RecipientDtos.plazaOf(plazaSource);
                if (dest != null) destinations.merge(dest, 1, Integer::sum);
            }

            UUID requestId = UUID.nameUUIDFromBytes((sender.getId() + "|" + fileKey + "|" + e.getKey()).getBytes(StandardCharsets.UTF_8));
            Optional<Guide> existing = findGenerated(requestId);
            if (existing.isEmpty() && !multiBranch) {
                // Archivos importados antes de incluir la dirección en el identificador.
                existing = findGenerated(UUID.nameUUIDFromBytes((sender.getId() + "|" + fileKey + "|" + key(first.name)).getBytes(StandardCharsets.UTF_8)));
            }
            // Duplicados: los mismos pedidos ya están en otra guía vigente del remitente (de cualquier usuario o archivo).
            List<String> dupOrders = List.of();
            if (existing.isEmpty() || !existing.get().getCreatedBy().getId().equals(CurrentUser.get().userId())) {
                List<Guide> dups = guideService.findDuplicateOrders(sender.getId(), orders, null);
                if (!dups.isEmpty()) {
                    if (existing.isEmpty()) existing = Optional.of(dups.get(0));
                    dupOrders = orders.stream().filter(o -> dups.stream().anyMatch(d -> GuideService.orderNumbers(d.getOrderReference()).contains(o))).toList();
                }
            }
            String notes = Text.truncate(Text.join(parsed.load != null ? "Carga " + parsed.load + "." : null,
                    lpns.isEmpty() ? null : "LPN: " + String.join(", ", lpns)), 1000);

            groups.add(new ImportGroup(requestId.toString(), first.name, orders, addressText, parsedAddress, count,
                    types.entrySet().stream().map(t -> new TypeCount(t.getKey(), t.getValue())).toList(), lpns, route, notes,
                    how, match == null ? null : RecipientDto.of(match), suggestions,
                    existing.map(Guide::getId).orElse(null), existing.map(Guide::displayReference).orElse(null), dupOrders, lines,
                    suggestedSubRoute, multiBranch ? br[0] : null, br[1], warnings));
        }
        groups.sort(Comparator.comparing(ImportGroup::clientName, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(g -> g.branch() == null ? 0 : g.branch()));
        String defaultDestination = destinations.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
        int total = groups.stream().mapToInt(ImportGroup::packages).sum();
        return new ImportPreview(file.getOriginalFilename(), sender.getId(), sender.getName(), parsed.load, parsed.route,
                parsed.declared, total, defaultDestination, groups, fileKey,
                sender.getDefaultShippingRoute() == null ? null : sender.getDefaultShippingRoute().getId(), parsed.ignored);
    }

    /** Guía vigente ya generada con ese renglón del archivo, por cualquier usuario (el identificador incluye al remitente). */
    private Optional<Guide> findGenerated(UUID requestId) {
        return guides.findFirstByClientRequestIdAndStatusNotOrderById(requestId, GuideStatus.CANCELADA);
    }

    /**
     * Bloques del cliente que vienen sin dirección: van con la sucursal que tiene el mismo pedido, o con la única
     * sucursal del cliente. Si tiene varias y no se sabe cuál, quedan aparte para que lo decida el usuario.
     */
    private static void placeWithoutAddress(Map<String, List<Block>> branches) {
        List<Block> loose = branches.get("");
        if (loose == null || branches.size() == 1) return;
        List<Map.Entry<String, List<Block>>> addressed = branches.entrySet().stream().filter(x -> !x.getKey().isEmpty()).toList();
        for (Block b : List.copyOf(loose)) {
            List<Block> target = addressed.size() == 1 ? addressed.get(0).getValue()
                    : addressed.stream().map(Map.Entry::getValue)
                            .filter(l -> !b.order.isBlank() && l.stream().anyMatch(x -> x.order.equals(b.order))).findFirst().orElse(null);
            if (target != null) {
                target.add(b);
                loose.remove(b);
            }
        }
        if (loose.isEmpty()) branches.remove("");
    }

    /**
     * Convierte la previsualización REVISADA en guías reales. Cada guía se crea en su propia transacción (un renglón con
     * error no revierte los demás) reutilizando todas las reglas de {@link GuideService#create} (folio, duplicados por
     * pedido, idempotencia por clientRequestId, agrupación en manifiesto). Reintentar con el mismo archivo no duplica.
     */
    public CommitResult commit(CommitRequest req) {
        SalterPrincipal p = CurrentUser.get();
        Sender sender = senders.requireAccessible(req.senderId());
        Long senderId = sender.getId();
        Long batchId = tx.execute(st -> batchFor(senderId, req.fileKey(), req.fileName(), req.load(), req.declaredPackages()).getId());
        List<CommitRowResult> rows = new ArrayList<>();
        int created = 0, skipped = 0, excluded = 0, rejected = 0, pieces = 0, excludedPieces = 0;
        for (CommitGroup grp : req.groups()) {
            int groupPieces = grp.items() == null ? 0 : grp.items().stream().mapToInt(i -> i.quantity() == null ? 0 : i.quantity()).sum();
            if (!grp.include()) {
                excluded++;
                excludedPieces += groupPieces;
                rows.add(new CommitRowResult(grp.requestId(), grp.clientName(), "EXCLUDED", "No seleccionada.", null, null, groupPieces, null));
                continue;
            }
            CommitRowResult r = commitOne(req, grp, senderId, batchId, groupPieces);
            rows.add(r);
            switch (r.outcome()) {
                case "CREATED" -> { created++; pieces += r.pieces(); }
                case "SKIPPED_EXISTING", "SKIPPED_DUPLICATE" -> skipped++;
                default -> rejected++;
            }
        }
        int fc = created, fs = skipped, fr = rejected;
        tx.executeWithoutResult(st -> audit.record("GUIDES_IMPORTED", "IMPORT_BATCH", batchId,
                Map.of("created", fc, "skipped", fs, "rejected", fr, "fileKey", req.fileKey(), "provisional", req.confirm())));
        List<ManifestTarget> targets = tx.execute(st -> manifestsOf(batchId));
        return new CommitResult(batchId, created, skipped, excluded, rejected, req.declaredPackages(), pieces, excludedPieces, rows, targets);
    }

    /** Lote del archivo (uno por remitente y archivo/carga); se crea la primera vez. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public GuideImportBatch batchFor(Long senderId, String fileKey, String fileName, String load, Integer declaredPackages) {
        return batches.findBySenderIdAndFileKey(senderId, fileKey).orElseGet(() -> {
            GuideImportBatch b = new GuideImportBatch();
            b.setSenderId(senderId);
            b.setFileKey(fileKey);
            b.setFileName(Text.truncate(Text.trimToNull(fileName), 200));
            b.setLoadCode(Text.truncate(Text.trimToNull(load), 60));
            b.setDeclaredPackages(declaredPackages);
            b.setCreatedBy(CurrentUser.get().userId());
            return batches.saveAndFlush(b);
        });
    }

    private List<ManifestTarget> manifestsOf(Long batchId) {
        Map<Long, ManifestTarget> out = new LinkedHashMap<>();
        for (Guide g : guides.findByImportBatchIdAndStatusOrderById(batchId, GuideStatus.BORRADOR)) {
            manifestGuides.findByGuideIdAndActiveTrue(g.getId()).ifPresent(mg -> {
                var m = mg.getManifest();
                ManifestTarget prev = out.get(m.getId());
                out.put(m.getId(), new ManifestTarget(m.getId(), m.getNumber(),
                        m.getShippingRoute() == null ? null : m.getShippingRoute().label(), prev == null ? 1 : prev.provisionalGuides() + 1));
            });
        }
        return new ArrayList<>(out.values());
    }

    /**
     * Cancela la importación: las guías PROVISIONALES del lote (sin folio) salen de su manifiesto y se cancelan. Como no
     * tomaron folio, el consecutivo no se pierde. Las que ya tienen folio (manifiesto cerrado) no se tocan.
     */
    @Transactional
    public DiscardResult discard(Long batchId) {
        SalterPrincipal p = CurrentUser.get();
        GuideImportBatch b = batches.findById(batchId).orElseThrow(() -> ApiException.notFound("Importación"));
        senders.requireAccessible(b.getSenderId());
        int n = 0;
        for (Guide g : guides.findByImportBatchIdAndStatusOrderById(batchId, GuideStatus.BORRADOR)) {
            if (!g.getCreatedBy().getId().equals(p.userId()) && !p.has(mx.salter.api.security.Permission.GUIDES_VIEW_ALL)) continue;
            Guide locked = guides.lockById(g.getId()).orElseThrow();
            var mg = manifestGuides.findByGuideIdAndActiveTrue(locked.getId());
            if (mg.isPresent() && mg.get().getManifest().getStatus() != mx.salter.api.manifest.Manifest.Status.BORRADOR) continue;
            guideService.discardProvisional(locked, "Se canceló la importación del archivo " + (b.getLoadCode() != null ? b.getLoadCode() : b.getFileName()) + ".");
            n++;
        }
        if (n == 0) throw ApiException.business("NOTHING_TO_DISCARD", "La importación no tiene guías provisionales que cancelar.");
        audit.record("GUIDES_IMPORT_DISCARDED", "IMPORT_BATCH", batchId, Map.of("discarded", n));
        return new DiscardResult(batchId, n);
    }

    private CommitRowResult commitOne(CommitRequest req, CommitGroup grp, Long senderId, Long batchId, int groupPieces) {
        UUID requestId;
        try {
            requestId = UUID.fromString(grp.requestId());
        } catch (IllegalArgumentException e) {
            return new CommitRowResult(grp.requestId(), grp.clientName(), "REJECTED", "Identificador de renglón no válido.", null, null, groupPieces, null);
        }
        if (grp.items() == null || grp.items().isEmpty()) {
            return new CommitRowResult(grp.requestId(), grp.clientName(), "REJECTED", "Agrega al menos un tipo de bulto con cantidad.", null, null, 0, null);
        }
        SalterPrincipal p = CurrentUser.get();
        // Reintento del mismo usuario con el mismo archivo: devuelve la guía ya generada.
        Optional<Guide> already = guides.findByCreatedByIdAndClientRequestId(p.userId(), requestId);
        if (already.isPresent()) {
            Guide g = already.get();
            return new CommitRowResult(grp.requestId(), grp.clientName(), "SKIPPED_EXISTING", "Ya se había generado con este archivo.",
                    g.getId(), g.getFolio(), g.pieces(), null);
        }
        boolean[] noRoute = {false};
        try {
            GuideDtos.GuideDto dto = tx.execute(st -> {
                Guide g = createGuide(senderId, batchId, grp, null, true, false);
                // «Confirmar» en la importación = guía PROVISIONAL en el manifiesto de su ruta: el folio se asigna al
                // confirmarla desde el manifiesto (consecutivo continuo; si se cancela, no se pierde ningún número).
                if (req.confirm() && guideService.makeProvisional(g, null).isEmpty()) noRoute[0] = true;
                return guideService.toDto(g);
            });
            String warning = grp.packages() != null && !grp.packages().isEmpty() && dto.packageCount() != null
                    && grp.packages().size() != dto.packageCount()
                    ? "El archivo trae " + grp.packages().size() + " LPN y la guía " + dto.packageCount() + " piezas." : null;
            if (noRoute[0]) warning = Text.join(warning, "Sin ruta de embarque: quedó como borrador fuera de manifiesto.");
            return new CommitRowResult(grp.requestId(), grp.clientName(), "CREATED", null, dto.id(), dto.folio(),
                    dto.packageCount() == null ? 0 : dto.packageCount(), warning);
        } catch (ApiException e) {
            if ("DUPLICATE_ORDER".equals(e.getCode())) {
                Object gs = e.getExtra().get("guides");
                String ref = gs instanceof List<?> l && !l.isEmpty() && l.get(0) instanceof Map<?, ?> m ? String.valueOf(m.get("reference")) : null;
                return new CommitRowResult(grp.requestId(), grp.clientName(), "SKIPPED_DUPLICATE", e.getMessage(), null, ref, groupPieces, null);
            }
            return new CommitRowResult(grp.requestId(), grp.clientName(), "REJECTED", e.getMessage(), null, null, groupPieces, null);
        } catch (org.springframework.dao.DataIntegrityViolationException e) {
            // Envío simultáneo del mismo renglón: la otra transacción ya lo creó.
            Optional<Guide> again = guides.findByCreatedByIdAndClientRequestId(p.userId(), requestId);
            if (again.isPresent()) {
                return new CommitRowResult(grp.requestId(), grp.clientName(), "SKIPPED_EXISTING", "Ya se había generado.", again.get().getId(),
                        again.get().getFolio(), again.get().pieces(), null);
            }
            return new CommitRowResult(grp.requestId(), grp.clientName(), "REJECTED", "No se pudo guardar la guía.", null, null, groupPieces, null);
        }
    }

    /**
     * Crea la guía (borrador, sin folio) de un renglón revisado, con todas las reglas de {@link GuideService#create}: da de
     * alta al cliente si es nuevo, conserva los LPN y la liga al lote del archivo ({@code fromFile}).
     * {@code routeAuthorized}: el cambio de ruta ya se autorizó y registró al elegirla en la preparación.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public Guide createGuide(Long senderId, Long batchId, CommitGroup grp, String serviceType, boolean fromFile, boolean routeAuthorized) {
        if (grp.recipientId() == null && ReportRows.isOperational(grp.clientName(), grp.orders())) {
            throw ApiException.business("NOT_A_CLIENT", "Es un rótulo del reporte (firma, chofer o totales), no un cliente.");
        }
        UUID requestId = UUID.fromString(grp.requestId());
        Long recipientId = grp.recipientId();
        GuideDtos.NewRecipientInput oneTime = null;
        if (recipientId == null) {
            if (CurrentUser.get().has(mx.salter.api.security.Permission.RECIPIENTS_MANAGE)) {
                recipientId = createOrMatchRecipient(senderId, grp.clientName(), grp.address(), grp.route(), grp.subRoute(), grp.branchOfId());
            } else {
                oneTime = new GuideDtos.NewRecipientInput(Text.truncate(grp.clientName().trim(), 120), null, null, null,
                        grp.address(), false, true);
            }
        }
        List<GuideDtos.ItemInput> items = grp.items().stream()
                .map(i -> new GuideDtos.ItemInput(null, Text.truncate(i.type().trim(), 60), java.math.BigDecimal.valueOf(i.quantity()), "PIEZA", null))
                .toList();
        GuideDtos.GuideRequest gr = new GuideDtos.GuideRequest(requestId, senderId, null, recipientId, oneTime, null,
                Text.truncate(Text.trimToNull(grp.orders()), 500), null,
                // El reporte de carga no trae peso ni medidas: el documento imprime NO APLICA.
                new GuideDtos.ShippingInput(null, Text.trimToNull(grp.destinationCode()), null, serviceType, null, true, true),
                items, Text.truncate(Text.trimToNull(grp.notes()), 1000), false, null, grp.allowDuplicateOrder(),
                grp.subRoute(), grp.shippingRouteId(), grp.routeChangeReason(), null);
        GuideDtos.CreateResult cr = guideService.create(gr, routeAuthorized);
        Guide g = guides.findById(cr.guide().id()).orElseThrow();
        if (cr.created()) {
            if (fromFile) g.setImportBatchId(batchId);
            if (grp.packages() != null) {
                for (CommitPackage pk : grp.packages()) {
                    String type = Text.trimToNull(pk.type());
                    packageRepo.save(new GuidePackage(g.getId(), Text.trimToNull(pk.lpn()), type == null ? "Bulto" : type,
                            Text.trimToNull(pk.order())));
                }
            }
        }
        return g;
    }

    /**
     * Alta del cliente en el catálogo con la dirección del archivo; si ya existe exactamente, se usa el existente.
     * Los duplicados se revisan ANTES de crear para no marcar la transacción del renglón como fallida.
     */
    public Long createOrMatchRecipient(Long senderId, String clientName, AddressDto a, String route, String subRoute, Long branchOfId) {
        String name = Text.truncate(clientName.trim(), 120);
        // Sucursal nueva de un cliente que ya existe: conserva su número de cliente.
        Recipient client = branchOfId == null ? null : recipientService.requireAccessible(branchOfId);
        if (client != null && !client.getSender().getId().equals(senderId)) {
            throw ApiException.business("RECIPIENT_SENDER_MISMATCH", "El cliente no pertenece al remitente.");
        }
        var check = recipientService.checkDuplicates(new mx.salter.api.recipient.RecipientDtos.DuplicateCheckRequest(senderId, name, null, null,
                a == null ? null : a.street(), a == null ? null : a.zip(), null));
        if (check.exactDuplicate()) {
            for (var m : check.matches()) {
                if (m.recipientId() != null && m.level() == mx.salter.api.recipient.DuplicateDetector.Level.EXACT) return m.recipientId();
            }
        }
        return recipientService.create(new mx.salter.api.recipient.RecipientDtos.RecipientRequest(senderId, name, null, null, null, a, null,
                client == null ? null : client.getClientCode(),
                Text.truncate(Text.trimToNull(route), 20), Text.truncate(Text.trimToNull(subRoute), 20), true, null,
                null, null, null)).id();
    }

    private record Parsed(List<Block> blocks, String load, String route, Integer declared, List<IgnoredRow> ignored, boolean atm) {}

    /**
     * Lee los renglones del reporte. Un renglón abre un cliente por su ESTRUCTURA (pedido válido, domicilio o LPN), no por
     * traer texto en la columna del nombre: firmas, totales y encabezados se imprimen en cualquier página, y los LPN que
     * siguen a ellos son del cliente anterior.
     */
    private static final class Reader {
        final List<Block> blocks = new ArrayList<>();
        final List<IgnoredRow> ignored = new ArrayList<>();
        final boolean atm;
        Block current;
        String load;
        String route;
        Integer declared;
        int pieces;
        int sectionPieces;
        /** Tras una firma o un total sólo cuentan los renglones con LPN o con la estructura completa de un cliente. */
        boolean footer;
        /** Renglón donde empezó {@code current} (el siguiente puede ser la segunda línea de su nombre). */
        int openedAt = -2;
        /** Posible segunda línea del nombre: {renglón, nombre, domicilio}; se decide con el renglón que sigue. */
        String[] tail;

        Reader(boolean atm) {
            this.atm = atm;
        }

        void read(int n, String name, String order, String address, String lpn, String type, String rowLoad, String rowRoute) {
            String joined = Text.normalize(String.join(" ", name, order, address, lpn, type, rowLoad, rowRoute));
            if (joined.isEmpty() && !ReportRows.isLabel(name + order + address + lpn + type)) return;
            if (ReportRows.isNameHeader(name) && (order.isEmpty() || ReportRows.isOrderHeader(order))) { // encabezado de otra página
                settleTail(true);
                return;
            }
            Matcher total = TOTAL.matcher(joined);
            if (total.find()) {
                settleTail(true);
                total(Integer.parseInt(total.group(1)));
                return;
            }
            boolean real = looksLikeLpn(lpn);
            boolean domicile = address.contains(",");
            if (name.matches("\\d{1,4}")) name = ""; // número de página en la columna del nombre ("22", "106")
            String shown = Text.truncate(Text.join(name, order, address, lpn, type), 120);
            if (isOperational(name, order, address, type, joined, real, domicile)) {
                settleTail(false);
                ignored.add(new IgnoredRow(n, shown, "Firma, rótulo o total del reporte"));
                if (real) addPackage(n, shown, lpn, type); // la firma quedó impresa sobre un bulto del cliente anterior
                else footer = true;
                return;
            }
            boolean valid = ReportRows.isOrder(order, atm);
            boolean typed = !type.isEmpty() && !ReportRows.isLabel(type);
            if (footer && !real) {
                boolean client = !name.isEmpty() && valid && (domicile || (!atm && typed));
                if (!client) {
                    if (name.isEmpty() && order.isEmpty() && domicile && missesZip(current) && endsWithZip(address)) {
                        current.address.append(' ').append(address); // la firma partió el domicilio en dos páginas
                    } else if (!name.isEmpty()) {
                        ignored.add(new IgnoredRow(n, shown, "Está después del cierre del reporte"));
                    }
                    return;
                }
            }
            footer = false;
            if (!rowLoad.isEmpty() && load == null) load = rowLoad;
            if (!rowRoute.isEmpty() && route == null) route = rowRoute;

            if (atm && !name.isEmpty() && order.isEmpty()) {
                boolean second = current != null && n == openedAt + 1;
                if (second && (domicile ? missesZip(current) : real)) { // segunda línea del cliente anterior
                    tail = new String[] {String.valueOf(n), name, address};
                    settleTail(true);
                    if (real || typed) addPackage(n, shown, lpn, type);
                    return;
                }
                if (!domicile && (!real || current != null)) {
                    settleTail(true);
                    if (second && type.isEmpty()) tail = new String[] {String.valueOf(n), name, address};
                    else ignored.add(new IgnoredRow(n, shown, real ? "Texto sin pedido ni domicilio: su bulto se sumó a " + current.name
                            : "Texto sin pedido, domicilio ni LPN"));
                    if (real) addPackage(n, shown, lpn, type);
                    return;
                }
            }
            settleTail(true);
            if (atm && !name.isEmpty() && !order.isEmpty() && !valid && !real && !domicile) {
                ignored.add(new IgnoredRow(n, shown, "Sin un pedido válido, domicilio ni LPN"));
                return;
            }
            if (!name.isEmpty()) {
                open(n, name, ReportRows.isLabel(order) ? "" : order, address, rowLoad, rowRoute);
                if (!lpn.isEmpty() || !type.isEmpty()) addPackage(n, shown, lpn, type);
            } else if (current != null && atm && real && valid && !order.equals(current.order)) {
                // Otro pedido del mismo cliente, sin repetir su nombre.
                open(n, current.name, order, domicile ? address : current.address.toString(), rowLoad, rowRoute);
                addPackage(n, shown, lpn, type);
            } else if (real || typed || (!atm && !lpn.isEmpty())) {
                addPackage(n, shown, lpn, type);
            } else if (current != null && !address.isEmpty()) {
                current.address.append(' ').append(address); // dirección partida en dos filas
            }
        }

        private boolean isOperational(String name, String order, String address, String type, String joined, boolean real, boolean domicile) {
            boolean nameLabel = ReportRows.isLabel(name), orderLabel = ReportRows.isLabel(order);
            if (name.isEmpty() && order.isEmpty()) {
                return !real && !domicile && (ReportRows.isLabel(address) || ReportRows.isLabel(type) || isSignatureRow(joined));
            }
            // «Chofer | Embarcador», «____ | ____», «JUAN PEREZ | Embarcador».
            if (orderLabel) return name.isEmpty() || nameLabel || !(real && domicile);
            if (order.isEmpty()) return nameLabel ? !domicile : !real && !domicile && isSignatureRow(joined);
            // «Total | 59»: el número no es un pedido si no hay domicilio ni bulto.
            return nameLabel && !real && !domicile && (atm || type.isEmpty() || ReportRows.isLabel(type));
        }

        private void open(int n, String name, String order, String address, String rowLoad, String rowRoute) {
            current = new Block(n, name, order, address, rowLoad.isEmpty() ? null : rowLoad, rowRoute.isEmpty() ? null : rowRoute);
            blocks.add(current);
            openedAt = n;
        }

        private void addPackage(int n, String shown, String lpn, String type) {
            pieces++;
            sectionPieces++;
            if (current == null) {
                ignored.add(new IgnoredRow(n, shown, "Bulto sin cliente: el archivo no dice a quién pertenece",
                        lpn.isEmpty() ? List.of() : List.of(lpn), false));
                return;
            }
            current.packages.add(new String[] {lpn.isEmpty() ? null : lpn, ReportRows.isLabel(type) ? "" : type});
        }

        /** Varias cargas en un archivo traen un total cada una: se suman, salvo que el total ya sea el acumulado. */
        private void total(int value) {
            if (declared == null || value == pieces) declared = value;
            else if (sectionPieces > 0) declared += value;
            sectionPieces = 0;
            footer = true;
        }

        private void settleTail(boolean belongs) {
            if (tail == null) return;
            if (belongs) {
                current.name = Text.join(current.name, tail[1]);
                if (!tail[2].isEmpty()) current.address.append(' ').append(tail[2]);
            } else {
                ignored.add(new IgnoredRow(Integer.parseInt(tail[0]), Text.truncate(Text.join(tail[1], tail[2]), 120), "Nombre sin pedido ni LPN (firma o nota)"));
            }
            tail = null;
        }

        private static boolean endsWithZip(String address) {
            return address.matches("(?s).*\\b\\d{5}\\s*$");
        }

        private static boolean missesZip(Block b) {
            return b != null && !endsWithZip(b.address.toString());
        }
    }

    private static Parsed parse(byte[] data) {
        try (Workbook wb = WorkbookFactory.create(new ByteArrayInputStream(data))) {
            Sheet sheet = wb.getSheetAt(0);
            DataFormatter fmt = new DataFormatter(Locale.forLanguageTag("es-MX"));
            Map<String, Integer> cols = findHeader(sheet, fmt);
            if (cols == null) {
                throw ApiException.badRequest("UNKNOWN_FORMAT",
                        "No se reconoce el formato: el archivo debe tener las columnas «Nombre de cliente», «Pedido» y «LPN».");
            }
            // Reporte de carga de Auto Todo: sólo él trae a la vez pedido, LPN, tipo de LPN y carga.
            Reader rd = new Reader(cols.keySet().containsAll(List.of("order", "lpn", "type", "load")));
            int rows = 0;
            for (Row row : sheet) {
                if (++rows > MAX_ROWS) throw ApiException.badRequest("TOO_MANY_ROWS", "El archivo tiene demasiadas filas.");
                rd.read(row.getRowNum() + 1, cell(row, cols.get("name"), fmt), cell(row, cols.get("order"), fmt), cell(row, cols.get("address"), fmt),
                        cell(row, cols.get("lpn"), fmt), cell(row, cols.get("type"), fmt), cell(row, cols.get("load"), fmt), cell(row, cols.get("route"), fmt));
            }
            rd.settleTail(false);
            List<Block> blocks = rd.blocks;
            List<IgnoredRow> ignored = rd.ignored;
            // Un cliente se reconoce por su RELACIÓN con los demás datos: pedido, domicilio o LPN. Un nombre suelto (el
            // chofer con una marca en «Tipo») no tiene ninguno de los que sí traen los demás clientes del archivo.
            boolean fileHasLpn = blocks.stream().anyMatch(GuideImportService::hasLpn);
            boolean fileHasOrders = blocks.stream().anyMatch(b -> !b.order.isBlank());
            blocks.removeIf(b -> {
                boolean noPackages = b.packages.isEmpty();
                boolean loose = b.order.isBlank() && !hasLpn(b) && (fileHasLpn || (fileHasOrders && b.address.toString().isBlank()));
                if (noPackages || loose) {
                    ignored.add(new IgnoredRow(b.row, Text.truncate(Text.join(b.name, b.order, b.address.toString()), 120),
                            noPackages ? "Sin bultos" : "Nombre sin pedido ni LPN (firma o nota)"));
                    return true;
                }
                return false;
            });
            ignored.sort(Comparator.comparingInt(IgnoredRow::row));
            return new Parsed(blocks, rd.load, rd.route, rd.declared, ignored, rd.atm);
        } catch (IOException | RuntimeException e) {
            if (e instanceof ApiException ae) throw ae;
            throw ApiException.badRequest("INVALID_FILE", "No se pudo leer el archivo. Usa el Excel del reporte de carga (.xlsx o .xls).");
        }
    }

    private static boolean hasLpn(Block b) {
        return b.packages.stream().anyMatch(pk -> looksLikeLpn(pk[0]));
    }

    /** Palabras del renglón donde el chofer firma de recibido (texto ya normalizado: minúsculas y sin acentos). */
    private static final Pattern SIGNATURE = Pattern.compile(
            "\\b(firma|firmas|firmo|recibi|recibido|recibio|recibe|chofer|operador|conductor|transportista|sello)\\b");

    /** LPN real ("OBLPN00_3088126", "LPN-4"): con algún dígito, sin espacios y no sólo un número corto (conteos del pie). */
    static boolean looksLikeLpn(String v) {
        if (v == null) return false;
        String t = v.trim();
        return t.length() >= 3 && !t.contains(" ") && t.matches(".*\\d.*") && !t.matches("\\d{1,4}") && !t.matches("[_\\-.]+");
    }

    static boolean isSignatureRow(String normalizedRow) {
        return SIGNATURE.matcher(normalizedRow).find();
    }

    /** Busca la fila de encabezados en cualquier parte de la hoja (la primera página puede venir sin ella). */
    private static Map<String, Integer> findHeader(Sheet sheet, DataFormatter fmt) {
        for (Row row : sheet) {
            Map<String, Integer> cols = new HashMap<>();
            for (Cell c : row) {
                String h = Text.normalize(fmt.formatCellValue(c));
                int i = c.getColumnIndex();
                switch (h) {
                    case "nombre de cliente", "cliente", "nombre del cliente" -> cols.putIfAbsent("name", i);
                    case "pedido", "pedidos", "no pedido", "numero de pedido" -> cols.putIfAbsent("order", i);
                    case "direccion" -> cols.putIfAbsent("address", i);
                    case "lpn" -> cols.putIfAbsent("lpn", i);
                    case "tipo lpn", "tipo", "tipo de bulto" -> cols.putIfAbsent("type", i);
                    case "carga" -> cols.putIfAbsent("load", i);
                    case "ruta" -> cols.putIfAbsent("route", i);
                    default -> { }
                }
            }
            if (cols.containsKey("name") && (cols.containsKey("lpn") || cols.containsKey("type"))) return cols;
        }
        return null;
    }

    private static String cell(Row row, Integer col, DataFormatter fmt) {
        if (col == null) return "";
        Cell c = row.getCell(col);
        if (c == null) return "";
        return fmt.formatCellValue(c).replace(' ', ' ').replace("�", "").trim();
    }

    /** "CARR ZACATEPEC ZAPATA, SN, Santa Rosa Treinta, Tlaltizapán de Zapata, , Mexico, Morelos, 62772" → partes. */
    static AddressDto parseAddress(String text) {
        List<String> parts = new ArrayList<>(Arrays.stream(text.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList());
        String zip = null;
        String state = null;
        if (!parts.isEmpty() && ZIP.matcher(parts.get(parts.size() - 1)).matches()) zip = parts.remove(parts.size() - 1);
        if (!parts.isEmpty()) state = parts.remove(parts.size() - 1);
        if (!parts.isEmpty() && Text.normalize(parts.get(parts.size() - 1)).equals("mexico")) parts.remove(parts.size() - 1);
        if (state != null && Text.normalize(state).equals("mexico")) state = parts.isEmpty() ? null : parts.remove(parts.size() - 1);
        String street = parts.isEmpty() ? null : parts.remove(0);
        // El número exterior suele venir como segunda parte ("SN", "800 A", "MZ 22").
        if (street != null && !parts.isEmpty() && parts.get(0).length() <= 14 && (parts.get(0).matches(".*\\d.*") || parts.get(0).equalsIgnoreCase("SN"))) {
            street = street + " " + parts.remove(0);
        }
        String neighborhood = parts.isEmpty() ? null : parts.remove(0);
        String city = parts.isEmpty() ? null : parts.remove(0);
        return new AddressDto(cut(street, 200), cut(neighborhood, 120), cut(city, 120), cut(state, 120), zip, null);
    }

    private static String cut(String v, int max) {
        return v == null ? null : Text.truncate(v, max);
    }

    /**
     * Elige, entre los clientes del catálogo con ese nombre, la sucursal con la misma dirección (C.P. y calle).
     * Si el archivo trae una sola dirección para el nombre y el catálogo un solo cliente, se usa ése (la dirección
     * puede venir escrita distinto). Con varias sucursales y ninguna coincidente no se elige: se agregan a {@code sameName}.
     */
    static Recipient pickBranch(List<Recipient> candidates, AddressDto address, boolean multiBranch, List<Recipient> sameName) {
        if (candidates.isEmpty()) return null;
        String zip = address == null ? null : Text.trimToNull(address.zip());
        String street = address == null ? "" : AddressKeys.of(address.street());
        Recipient byStreet = null;
        int byStreetCount = 0;
        List<Recipient> byZip = new ArrayList<>();
        for (Recipient r : candidates) {
            if (r.getAddress() == null) continue;
            boolean sameZip = zip != null && zip.equals(Text.trimToNull(r.getAddress().getZip()));
            String rs = AddressKeys.of(r.getAddress().getStreet());
            boolean sameStreet = !street.isEmpty() && !rs.isEmpty() && ((street + " ").startsWith(rs + " ") || (rs + " ").startsWith(street + " "));
            if (sameStreet && (sameZip || zip == null || r.getAddress().getZip() == null)) {
                byStreet = r;
                byStreetCount++;
            }
            // Mismo C.P. pero otra calle u otro número = otra sucursal.
            if (sameZip && !AddressKeys.differentStreet(street, rs)) byZip.add(r);
        }
        if (byStreetCount == 1) return byStreet;
        if (byZip.size() == 1 && (multiBranch || candidates.size() > 1)) return byZip.get(0);
        if (!multiBranch && candidates.size() == 1) {
            // Un solo registro con ese nombre: es él, salvo que su domicilio sea claramente otro (otro C.P. u otra calle).
            var ca = candidates.get(0).getAddress();
            String cz = ca == null ? null : Text.trimToNull(ca.getZip());
            boolean otherZip = zip != null && cz != null && !zip.equals(cz);
            if (!otherZip && (ca == null || !AddressKeys.differentStreet(street, ca.getStreet()))) return candidates.get(0);
        }
        sameName.addAll(candidates);
        return null;
    }

    private static String key(String name) {
        return String.join(" ", words(name));
    }

    /** Mismas palabras en cualquier orden: "PEREZ LOPEZ ANA" = "ANA PEREZ LOPEZ". */
    private static String wordsKey(String name) {
        return String.join(" ", new TreeSet<>(words(name)));
    }

    private static List<String> words(String name) {
        return Arrays.stream(Text.normalize(name).replace('.', ' ').replace('-', ' ').split(" ")).filter(w -> !w.isBlank()).toList();
    }

    private static long sharedWords(String name, Recipient r) {
        List<String> mine = words(name).stream().filter(w -> w.length() > 2).toList();
        return words(r.fullName()).stream().filter(mine::contains).distinct().count();
    }

    /** Un único cliente del catálogo con 2+ palabras del nombre en común y el mismo código postal. */
    static Recipient probable(String name, String zip, List<Recipient> catalog) {
        if (zip == null || zip.isBlank()) return null;
        List<Recipient> hits = catalog.stream()
                .filter(r -> r.getAddress() != null && zip.equals(r.getAddress().getZip()))
                .filter(r -> sharedWords(name, r) >= 2)
                .toList();
        return hits.size() == 1 ? hits.get(0) : null;
    }

    /** Subruta común a todos los clientes del catálogo con el mismo municipio y ruta; null si no hay o hay varias. */
    static String subRouteByCity(String city, String route, List<Recipient> catalog) {
        if (city == null || city.isBlank()) return null;
        String c = Text.normalize(city);
        String rt = route == null ? null : route.trim();
        java.util.Set<String> found = new TreeSet<>();
        for (Recipient r : catalog) {
            if (r.getSubRoute() == null || r.getAddress() == null || !c.equals(Text.normalize(r.getAddress().getCity()))) continue;
            if (rt != null && r.getRoute() != null && !rt.equalsIgnoreCase(r.getRoute().trim())) continue;
            found.add(r.getSubRoute());
        }
        return found.size() == 1 ? found.iterator().next() : null;
    }

    /** Sugerencias cuando no hay coincidencia: clientes del catálogo que comparten 2+ palabras del nombre. */
    private static List<RecipientDto> suggest(String name, List<Recipient> catalog) {
        List<String> mine = words(name).stream().filter(w -> w.length() > 2).toList();
        if (mine.size() < 2) return List.of();
        record Scored(Recipient r, long score) {}
        return catalog.stream()
                .map(r -> new Scored(r, words(r.fullName()).stream().filter(mine::contains).distinct().count()))
                .filter(s -> s.score() >= 2)
                .sorted(Comparator.comparingLong(Scored::score).reversed())
                .limit(3)
                .map(s -> RecipientDto.of(s.r()))
                .collect(Collectors.toList());
    }

    private static String capitalize(String v) {
        String t = v.trim().toLowerCase(Locale.forLanguageTag("es-MX"));
        return t.isEmpty() ? t : Character.toUpperCase(t.charAt(0)) + t.substring(1);
    }

    private static String sha(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
