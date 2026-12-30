package mx.salter.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.HttpMethod.DELETE;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.http.HttpMethod.PUT;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;

/** Importar = guardar: la preparación vive en PostgreSQL desde que se sube el Excel hasta que se generan las guías. */
class PreparacionManifiestoTest extends IntegrationTestBase {
    @Autowired JdbcTemplate db;

    private static final String[] HEAD = {"Nombre de cliente", "Pedido", "Dirección", "LPN", "Tipo LPN", "Carga", "Ruta"};

    private static byte[] excel(List<String[]> rows) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet s = wb.createSheet("Hoja1");
            for (int i = 0; i < rows.size(); i++) {
                Row r = s.createRow(i);
                for (int j = 0; j < rows.get(i).length; j++) if (rows.get(i)[j] != null) r.createCell(20 + j).setCellValue(rows.get(i)[j]);
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    /** 15 clientes, 23 pedidos y 70 piezas, encabezado repetido a la mitad y la firma del chofer al final. */
    private static byte[] reporte(String load, int orderBase) throws Exception {
        List<String[]> rows = new ArrayList<>();
        rows.add(HEAD);
        int lpn = 1, order = orderBase, left = 70;
        for (int c = 1; c <= 15; c++) {
            if (c == 8) rows.add(HEAD);
            int orders = c <= 8 ? 2 : 1;                   // 8×2 + 7×1 = 23
            int pieces = c == 15 ? left : c <= 8 ? 5 : 4;  // 8×5 + 6×4 = 64, y 6 el último
            left -= pieces;
            for (int o = 0; o < orders; o++) {
                int n = orders == 1 ? pieces : o == 0 ? 2 : pieces - 2;
                String dir = "CALLE " + c + ", " + (100 + c) + ", Centro, Jojutla, , Mexico, Morelos, 62900";
                for (int k = 0; k < n; k++) {
                    rows.add(k == 0 ? new String[] {"CLIENTE NUMERO " + (char) ('A' + c), String.valueOf(order), dir, "LPN-" + load + "-" + lpn++, "Caja", load, "74"}
                            : new String[] {null, null, null, "LPN-" + load + "-" + lpn++, k % 2 == 0 ? "Atado" : "Caja", load, null});
                }
                order++;
            }
        }
        rows.add(new String[] {null, null, null, "Total de bultos: 70"});
        rows.add(new String[] {"JUAN PEREZ RAMIREZ", null, null, null, "X", null, null});
        rows.add(new String[] {"Nombre y firma del chofer", null, null, null, null, null, null});
        return excel(rows);
    }

    private Res upload(String token, long sender, byte[] file) throws Exception {
        var res = mvc.perform(multipart("/api/preparations/import")
                .file(new MockMultipartFile("file", "carga.xlsx", "application/octet-stream", file)).param("senderId", String.valueOf(sender))
                .header("Authorization", "Bearer " + token).header("X-Requested-With", "test")).andReturn().getResponse();
        return new Res(res.getStatus(), json.readTree(res.getContentAsByteArray()));
    }

    private JsonNode imported(String token, long sender, byte[] file) throws Exception {
        Res r = upload(token, sender, file);
        assertThat(r.status()).as(String.valueOf(r.body())).isEqualTo(200);
        return r.body();
    }

    private long route(String admin, String code) throws Exception {
        return call(POST, "/api/shipping-routes", admin, Map.of("code", code, "name", "Ruta " + code)).body().get("id").asLong();
    }

    private long sender(String admin, String name, Long routeId) throws Exception {
        Map<String, Object> b = new HashMap<>(Map.of("name", name, "kind", "EMPRESA", "plazaCode", "PBA"));
        if (routeId != null) b.put("defaultShippingRouteId", routeId);
        return call(POST, "/api/senders", admin, b).body().get("id").asLong();
    }

    private static Map<String, Object> manual(long version, String name, String street, String orders, Object... typeQty) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 0; i < typeQty.length; i += 2) items.add(Map.of("type", typeQty[i], "quantity", typeQty[i + 1]));
        Map<String, Object> m = new HashMap<>();
        m.put("version", version);
        m.put("requestId", UUID.randomUUID().toString());
        m.put("clientName", name);
        m.put("address", Map.of("street", street, "neighborhood", "Centro", "city", "Jojutla", "state", "Morelos", "zip", "62900"));
        m.put("orders", orders);
        m.put("items", items);
        return m;
    }

    private JsonNode ok(Res r) {
        assertThat(r.status()).as(String.valueOf(r.body())).isEqualTo(200);
        return r.body();
    }

    private static long v(JsonNode p) {
        return p.get("version").asLong();
    }

    private static void count(JsonNode c, int guides, int orders, int pieces) {
        assertThat(List.of(c.get("guides").asInt(), c.get("orders").asInt(), c.get("pieces").asInt())).containsExactly(guides, orders, pieces);
    }

    /** Importa y fija la plaza de destino general (obligatoria para generar guías). */
    private JsonNode ready(String token, long sender, byte[] file) throws Exception {
        JsonNode p = imported(token, sender, file).get("current");
        assertThat(p.get("rows").get(0).get("issues").toString()).contains("plaza de destino");
        JsonNode q = ok(call(PUT, "/api/preparations/" + p.get("id").asLong(), token,
                Map.of("version", v(p), "defaultDestination", "cva", "keepLpn", true, "notesFromFile", true)));
        assertThat(q.get("rows").get(0).get("issues")).isEmpty();
        return q;
    }

    private Integer guidesOf(long sender) {
        return db.queryForObject("select count(*) from guides where sender_id = ?", Integer.class, sender);
    }

    @Test
    void importarGuardaYSeContinuaDondeSeQuedo() throws Exception {
        String admin = admin();
        long route = route(admin, "PR1"), sender = sender(admin, "Alfa Tau Mu", route);
        JsonNode r = imported(admin, sender, reporte("CARGA-P1", 100100));
        assertThat(r.get("resumed").asBoolean()).isFalse();
        JsonNode p = r.get("current");
        long id = p.get("id").asLong();
        // 15 clientes + firma del chofer → 15 guías; cantidades originales intactas
        assertThat(p.get("rows")).hasSize(15);
        count(p.get("totals").get("original"), 15, 23, 70);
        count(p.get("totals").get("total"), 15, 23, 70);
        assertThat(p.get("declaredPackages").asInt()).isEqualTo(70);
        assertThat(p.get("ignoredRows").toString()).contains("JUAN PEREZ RAMIREZ").doesNotContain("CLIENTE NUMERO");
        assertThat(p.get("rows").toString()).doesNotContain("JUAN PEREZ RAMIREZ");
        assertThat(p.get("shippingRoute").get("id").asLong()).isEqualTo(route);
        assertThat(guidesOf(sender)).isZero(); // sin guías ni folios

        // + Agregar guía: 1 guía, 1 pedido, 3 piezas
        Map<String, Object> one = manual(v(p), "MOSTRADOR UNO", "Hidalgo 5", "900001", "Caja", 2, "Sobre", 1);
        JsonNode p2 = ok(call(POST, "/api/preparations/" + id + "/rows", admin, one));
        count(p2.get("totals").get("excel"), 15, 23, 70);
        count(p2.get("totals").get("manual"), 1, 1, 3);
        count(p2.get("totals").get("total"), 16, 24, 73);
        // Doble clic: mismo identificador, no se agrega dos veces
        assertThat(ok(call(POST, "/api/preparations/" + id + "/rows", admin, one)).get("rows")).hasSize(16);
        // Versión vieja: no sobrescribe en silencio
        Res stale = call(POST, "/api/preparations/" + id + "/rows", admin, manual(v(p), "OTRO", "Hidalgo 9", "900009", "Caja", 1));
        assertThat(stale.status()).isEqualTo(409);
        assertThat(stale.body().get("code").asText()).isEqualTo("CONCURRENT_MODIFICATION");
        JsonNode p3 = ok(call(POST, "/api/preparations/" + id + "/rows", admin, manual(v(p2), "MOSTRADOR DOS", "Hidalgo 7", "900002", "Tarima", 1)));

        // Incompleta: sin cantidad no se agrega
        Map<String, Object> bad = manual(v(p3), "SIN CANTIDAD", "Hidalgo 8", "900003");
        bad.put("items", List.of(Map.of("type", "Caja")));
        assertThat(call(POST, "/api/preparations/" + id + "/rows", admin, bad).status()).isEqualTo(400);

        // Reordenar: la última manual pasa al principio. Eliminar una manual sí; una del Excel no.
        List<Long> ids = new ArrayList<>();
        p3.get("rows").forEach(x -> ids.add(x.get("id").asLong()));
        long last = ids.remove(ids.size() - 1);
        ids.add(0, last);
        JsonNode p4 = ok(call(PUT, "/api/preparations/" + id + "/order", admin, Map.of("version", v(p3), "rowIds", ids)));
        assertThat(p4.get("rows").get(0).get("clientName").asText()).isEqualTo("MOSTRADOR DOS");
        assertThat(call(DELETE, "/api/preparations/" + id + "/rows/" + ids.get(1) + "?version=" + v(p4), admin, null).status()).isEqualTo(422);
        // Observaciones
        ok(call(PUT, "/api/preparations/" + id, admin, Map.of("version", v(p4), "notes", "Sale 6 am", "keepLpn", true, "notesFromFile", true)));

        // «Cerrar el navegador y volver»: otra sesión lee lo mismo, y volver a subir el Excel continúa sin duplicar
        String again = admin();
        JsonNode back = ok(call(GET, "/api/preparations/" + id, again, null));
        assertThat(back.get("rows")).hasSize(17);
        assertThat(back.get("notes").asText()).isEqualTo("Sale 6 am");
        assertThat(back.get("rows").get(0).get("clientName").asText()).isEqualTo("MOSTRADOR DOS");
        JsonNode resumed = imported(again, sender, reporte("CARGA-P1", 100100));
        assertThat(resumed.get("resumed").asBoolean()).isTrue();
        assertThat(resumed.get("current").get("id").asLong()).isEqualTo(id);
        assertThat(resumed.get("current").get("rows")).hasSize(17);
        JsonNode list = ok(call(GET, "/api/preparations?status=EN_PREPARACION&senderId=" + sender + "&shippingRouteId=" + route, again, null));
        assertThat(list.get("items") != null ? list.get("items") : list.get("content")).hasSize(1);
    }

    @Test
    void confirmaConFoliosConsecutivosUnaSolaVezYCancelarNoLosGasta() throws Exception {
        String admin = admin();
        long route = route(admin, "PR2"), sender = sender(admin, "Beta Tau Mu", route);
        // Se cancela una preparación completa: no gasta folios
        JsonNode x = imported(admin, sender, reporte("CARGA-X", 200100)).get("current");
        ok(call(POST, "/api/preparations/" + x.get("id").asLong() + "/cancel", admin, Map.of("version", v(x), "reason", "No sale")));

        JsonNode p = ready(admin, sender, reporte("CARGA-P2", 210100));
        long id = p.get("id").asLong();
        p = ok(call(POST, "/api/preparations/" + id + "/rows", admin, manual(v(p), "MOSTRADOR", "Hidalgo 5", "910001", "Caja", 3)));
        p = ok(call(PUT, "/api/preparations/" + id, admin, Map.of("version", v(p), "notes", "Entregar temprano", "defaultDestination", "CVA",
                "keepLpn", true, "notesFromFile", true)));
        Map<String, Object> body = Map.of("version", v(p), "assignFolios", true);
        // Doble clic simultáneo
        var pool = Executors.newFixedThreadPool(2);
        Callable<Res> c = () -> call(POST, "/api/preparations/" + id + "/confirm", admin, body);
        var results = pool.invokeAll(List.of(c, c));
        pool.shutdown();
        for (var f : results) assertThat(f.get().status()).as(String.valueOf(f.get().body())).isEqualTo(200);
        assertThat(guidesOf(sender)).isEqualTo(16);
        JsonNode done = ok(call(GET, "/api/preparations/" + id, admin, null));
        // Las observaciones llegan al manifiesto y la guía importada imprime NO APLICA en peso y dimensiones
        assertThat(ok(call(GET, "/api/manifests/" + done.get("manifest").get("id").asLong(), admin, null)).get("notes").asText()).contains("Entregar temprano");
        JsonNode shipping = ok(call(GET, "/api/guides/" + done.get("rows").get(0).get("guideId").asLong(), admin, null)).get("shipping");
        assertThat(shipping.get("weightNotApplicable").asBoolean() && shipping.get("dimensionsNotApplicable").asBoolean()).isTrue();

        assertThat(done.get("status").asText()).isEqualTo("CONFIRMADA");
        List<String> folios = new ArrayList<>();
        done.get("rows").forEach(r -> folios.add(r.get("folio").asText()));
        for (int i = 0; i < 16; i++) assertThat(Integer.parseInt(folios.get(i).replaceAll("\\D", ""))).isEqualTo(i + 1);

        // Un solo manifiesto con las 16, aún en preparación; manual aparte del Excel
        JsonNode m = ok(call(GET, "/api/manifests/" + done.get("manifest").get("id").asLong(), admin, null));
        assertThat(m.get("status").asText()).isEqualTo("BORRADOR");
        assertThat(m.get("guideCount").asInt()).isEqualTo(16);
        count(m.get("review").get("excel"), 15, 23, 70);
        count(m.get("review").get("manual"), 1, 1, 3);
        assertThat(m.get("review").get("batches").get(0).get("difference").asInt()).isZero();
        assertThat(m.get("guides").get(0).get("shippingRoute").get("id").asLong()).isEqualTo(route);
        // El filtro por remitente encuentra manifiestos agrupados por ruta
        assertThat(call(GET, "/api/manifests?senderId=" + sender, admin, null).body().toString()).contains(m.get("number").asText());

        // El mismo archivo otra vez: ya se generó
        Res dup = upload(admin, sender, reporte("CARGA-P2", 210100));
        assertThat(dup.status()).isEqualTo(409);
        assertThat(dup.body().get("code").asText()).isEqualTo("ALREADY_IMPORTED");
    }

    @Test
    void siUnaGuiaFallaNoSeGeneraNinguna() throws Exception {
        String admin = admin();
        long route = route(admin, "PR3"), sender = sender(admin, "Gama Tau Mu", route);
        JsonNode p = ready(admin, sender, reporte("CARGA-P3", 300100));
        long id = p.get("id").asLong();
        // Pedido repetido con una del Excel: queda marcada y bloquea hasta decidir
        JsonNode q = ok(call(POST, "/api/preparations/" + id + "/rows", admin, manual(v(p), "REPETIDO", "Hidalgo 5", "300100", "Caja", 1)));
        JsonNode row = q.get("rows").get(15);
        assertThat(row.get("issues").toString()).contains("300100");
        Res no = call(POST, "/api/preparations/" + id + "/confirm", admin, Map.of("version", v(q), "assignFolios", true));
        assertThat(no.status()).isEqualTo(422);
        assertThat(guidesOf(sender)).isZero();
        Map<String, Object> fix = manual(v(q), "REPETIDO", "Hidalgo 5", "300100", "Caja", 1);
        fix.put("allowDuplicateOrder", true);
        q = ok(call(PUT, "/api/preparations/" + id + "/rows/" + row.get("id").asLong(), admin, fix));
        ok(call(POST, "/api/preparations/" + id + "/confirm", admin, Map.of("version", v(q), "assignFolios", true)));
        assertThat(guidesOf(sender)).isEqualTo(16);
    }

    @Test
    void variosEquiposEntranALaVezConLaMismaCuenta() throws Exception {
        String admin = admin();
        assertThat(admin).isNotBlank();
        Callable<String> login = this::admin;
        var pool = Executors.newFixedThreadPool(4);
        var tokens = pool.invokeAll(List.of(login, login, login, login));
        pool.shutdown();
        for (var t : tokens) assertThat(t.get()).isNotBlank();
    }

    @Test
    void sucursalesSeparadasYAvisoDeDireccionParecida() throws Exception {
        String admin = admin();
        long route = route(admin, "PR4"), sender = sender(admin, "Delta Tau Mu", route);
        List<String[]> f = List.of(HEAD,
                new String[] {"REFACCIONES NORTE", "400001", "AV. JUAREZ, 10, Centro, Jojutla, , Mexico, Morelos, 62900", "L-1", "Caja", "CARGA-S", "74"},
                new String[] {"REFACCIONES NORTE", "400002", "Avenida Juárez No. 10, Centro, Jojutla, , Mexico, Morelos, 62900", "L-2", "Caja", "CARGA-S", "74"},
                new String[] {"REFACCIONES NORTE", "400003", "REFORMA, 200, Del Valle, Cuautla, , Mexico, Morelos, 62740", "L-3", "Caja", "CARGA-S", "74"},
                new String[] {"REFACCIONES NORTE", "400004", "JUAREZ, 10, Centro, Jojutla, , Mexico, Morelos, 62900", "L-4", "Caja", "CARGA-S", "74"});
        JsonNode p = ready(admin, sender, excel(f));
        assertThat(p.get("rows")).hasSize(3); // misma dirección escrita distinto se junta; las demás, no
        assertThat(p.get("rows").get(0).get("orders").asText()).isEqualTo("400001, 400002");
        assertThat(p.get("rows").get(2).get("warnings").toString()).contains("Dirección muy parecida");
        JsonNode done = ok(call(POST, "/api/preparations/" + p.get("id").asLong() + "/confirm", admin, Map.of("version", v(p), "assignFolios", true)));
        // Cada sucursal es un destinatario distinto del catálogo
        assertThat(done.get("rows").findValuesAsText("recipientId").stream().distinct()).hasSize(3);
    }

    @Test
    void variasRutasYCambioDeRutaConMotivo() throws Exception {
        String admin = admin();
        long r1 = route(admin, "PR5"), r2 = route(admin, "PR6"), sender = sender(admin, "Epsilon Tau Mu", null);
        List<String[]> f = List.of(HEAD,
                new String[] {"CLIENTE RUTA UNO", "500001", "CALLE 1, 1, Centro, Jojutla, , Mexico, Morelos, 62900", "R-1", "Caja", "CARGA-R", "PR5"},
                new String[] {"CLIENTE RUTA UNO BIS", "500003", "CALLE 3, 3, Centro, Jojutla, , Mexico, Morelos, 62900", "R-3", "Caja", "CARGA-R", "PR5"},
                new String[] {"CLIENTE RUTA DOS", "500002", "CALLE 2, 2, Centro, Cuautla, , Mexico, Morelos, 62740", "R-2", "Caja", "CARGA-R", "PR6"});
        JsonNode imp = imported(admin, sender, excel(f));
        assertThat(imp.get("preparations")).hasSize(2); // una por ruta, mismo lote
        JsonNode p = imp.get("current");
        assertThat(p.get("shippingRoute").get("id").asLong()).isEqualTo(r1);
        String base = "/api/preparations/" + p.get("id").asLong();
        long row = p.get("rows").get(0).get("id").asLong();
        assertThat(call(POST, base + "/rows/" + row + "/route", admin, Map.of("version", v(p), "shippingRouteId", r2)).status()).isEqualTo(400);
        JsonNode moved = ok(call(POST, base + "/rows/" + row + "/route", admin, Map.of("version", v(p), "shippingRouteId", r2, "reason", "Va con la otra unidad")));
        assertThat(moved.get("rows")).hasSize(1);
        assertThat(moved.get("siblings").toString()).contains("\"guides\":2");
        // La ruta completa se junta con la preparación que ya existe en esa ruta: nunca hay dos
        JsonNode joined = ok(call(POST, base + "/route", admin, Map.of("version", v(moved), "shippingRouteId", r2, "reason", "Una sola unidad")));
        assertThat(joined.get("rows")).hasSize(3);
        assertThat(joined.get("siblings")).hasSize(1);
    }

    @Test
    void operacionesPreparaSinFoliosYOtroRemitenteNoVe() throws Exception {
        String admin = admin();
        long route = route(admin, "PR7"), sender = sender(admin, "Zeta Tau Mu", route), other = sender(admin, "Eta Tau Mu", route);
        String ops = user(admin, "OPERACIONES", null, null), ajeno = user(admin, "REMITENTE", other, null), propio = user(admin, "REMITENTE", sender, null);
        JsonNode p = ready(ops, sender, reporte("CARGA-O", 600100));
        long id = p.get("id").asLong();
        assertThat(call(GET, "/api/preparations/" + id, ajeno, null).status()).isEqualTo(404);
        assertThat(call(GET, "/api/preparations", ajeno, null).body().toString()).doesNotContain("Zeta Tau Mu");
        assertThat(call(GET, "/api/preparations/" + id, propio, null).status()).isEqualTo(200);
        assertThat(call(POST, "/api/preparations/" + id + "/confirm", ops, Map.of("version", v(p), "assignFolios", true)).status()).isEqualTo(403);
        // Operaciones las incorpora como provisionales; quien tiene permiso las confirma en el manifiesto, sin cerrarlo
        JsonNode sent = ok(call(POST, "/api/preparations/" + id + "/confirm", ops, Map.of("version", v(p), "assignFolios", false)));
        assertThat(sent.get("rows").get(0).hasNonNull("folio")).isFalse();
        long mid = sent.get("manifest").get("id").asLong();
        assertThat(call(POST, "/api/manifests/" + mid + "/guides/confirm", ops, null).status()).isEqualTo(403);
        JsonNode m = ok(call(POST, "/api/manifests/" + mid + "/guides/confirm", admin, null));
        assertThat(m.get("status").asText()).isEqualTo("BORRADOR");
        assertThat(m.get("guides").get(0).get("status").asText()).isEqualTo("CONFIRMADA");

        // Traslado entre locales: auditado, con motivo, y sin tocar la ruta ni el estado
        long gid = m.get("guides").get(0).get("id").asLong();
        assertThat(call(POST, "/api/guides/" + gid + "/transfer", ops, Map.of("location", "Local Cuautla")).status()).isEqualTo(400);
        assertThat(call(POST, "/api/guides/" + gid + "/transfer", propio, Map.of("location", "X", "reason", "Y")).status()).isEqualTo(403);
        JsonNode g = ok(call(POST, "/api/guides/" + gid + "/transfer", ops, Map.of("location", "Local Cuautla", "reason", "Falta de espacio")));
        assertThat(g.get("currentLocation").asText()).isEqualTo("Local Cuautla");
        assertThat(g.get("status").asText()).isEqualTo("CONFIRMADA");
        assertThat(g.get("movements").toString()).contains("TRASLADO", "Falta de espacio");

        // Reporte por sucursal (dirección), sin LPN ni correo
        String csv = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/reports/guides/export?format=csv&branch=calle 3 103&senderId=" + sender)
                .header("Authorization", "Bearer " + admin)).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(csv.trim().split("\r\n")).hasSize(2);
        assertThat(csv).contains("Sucursal", "Usuario OPERACIONES").doesNotContain("LPN", "DPN", "@test.local");
    }

    @Test
    void productividadPorOperadorCuentaPedidosTransportados() throws Exception {
        String admin = admin();
        long route = route(admin, "PR8"), sender = sender(admin, "Theta Tau Mu", route), courier = createCourier(admin, "Operador Ocho");
        JsonNode p = ready(admin, sender, reporte("CARGA-T", 700100));
        JsonNode done = ok(call(POST, "/api/preparations/" + p.get("id").asLong() + "/confirm", admin, Map.of("version", v(p), "assignFolios", true)));
        String m = "/api/manifests/" + done.get("manifest").get("id").asLong();
        ok(call(POST, m + "/close", admin, null));
        JsonNode closed = ok(call(GET, m, admin, null));
        assertThat(call(POST, m + "/dispatch", admin, Map.of("courierId", courier, "version", v(closed))).status()).isEqualTo(422); // cerrar no autoriza
        JsonNode auth = ok(call(POST, m + "/authorize", admin, Map.of("version", v(closed))));
        ok(call(POST, m + "/dispatch", admin, Map.of("courierId", courier, "version", v(auth))));
        JsonNode by = null;
        for (JsonNode c : ok(call(GET, "/api/reports/summary?senderId=" + sender, admin, null)).get("byCourier")) if (c.get("courier_id").asLong() == courier) by = c;
        assertThat(by).isNotNull();
        assertThat(List.of(by.get("guides_transported").asInt(), by.get("orders_transported").asInt(), by.get("pieces_transported").asInt(), by.get("delivered").asInt()))
                .containsExactly(15, 23, 70, 0);
        // El repartidor ve la foto y la ubicación sólo de los locales que tiene asignados
        String rep = user(admin, "REPARTIDOR", null, courier);
        long rcpt = done.get("rows").get(0).get("recipientId").asLong();
        assertThat(call(GET, "/api/attachments/RECIPIENT/" + rcpt, rep, null).status()).isEqualTo(200);
        long lejano = call(POST, "/api/recipients", admin, Map.of("senderId", sender, "firstName", "Sin entrega", "address", Map.of("street", "Z 1", "city", "Y"))).body().get("id").asLong();
        assertThat(call(GET, "/api/attachments/RECIPIENT/" + lejano, rep, null).status()).isEqualTo(404);
    }
}
