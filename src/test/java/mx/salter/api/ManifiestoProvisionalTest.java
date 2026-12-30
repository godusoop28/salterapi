package mx.salter.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

/**
 * Cambios pedidos por el cliente (dic 2026) para la importación de Auto Todo:
 * firma del chofer que no es cliente, sucursales por dirección de entrega, guías provisionales en el manifiesto con
 * folio al cerrarlo (sin perder números si se cancela) y guías extemporáneas en el mismo consecutivo.
 */
class ManifiestoProvisionalTest extends IntegrationTestBase {

    private static byte[] excel(String[][] rows) throws Exception {
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            Sheet s = wb.createSheet("Hoja1");
            for (int i = 0; i < rows.length; i++) {
                Row r = s.createRow(i);
                for (int j = 0; j < rows[i].length; j++) if (rows[i][j] != null) r.createCell(20 + j).setCellValue(rows[i][j]);
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    private JsonNode preview(String token, long sender, byte[] file) throws Exception {
        var res = mvc.perform(multipart("/api/guides/import/preview")
                .file(new MockMultipartFile("file", "carga.xlsx", "application/octet-stream", file)).param("senderId", String.valueOf(sender))
                .header("Authorization", "Bearer " + token).header("X-Requested-With", "test")).andReturn().getResponse();
        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(200);
        return json.readTree(res.getContentAsByteArray());
    }

    private long route(String admin, String code) throws Exception {
        Res r = call(POST, "/api/shipping-routes", admin, Map.of("code", code, "name", "Ruta " + code));
        assertThat(r.status()).as(String.valueOf(r.body())).isEqualTo(201);
        return r.body().get("id").asLong();
    }

    private long sender(String admin, String name, long routeId) throws Exception {
        Res r = call(POST, "/api/senders", admin, Map.of("name", name, "kind", "EMPRESA", "plazaCode", "CVA",
                "address", Map.of("city", "Cuernavaca", "state", "Morelos"), "defaultShippingRouteId", routeId));
        assertThat(r.status()).as(String.valueOf(r.body())).isEqualTo(201);
        return r.body().get("id").asLong();
    }

    /** Confirma la previsualización tal cual (todas las guías, destino CVA). */
    private JsonNode commit(String token, JsonNode p, boolean confirm) throws Exception {
        List<Map<String, Object>> groups = new ArrayList<>();
        for (JsonNode g : p.get("groups")) {
            Map<String, Object> m = new HashMap<>();
            m.put("requestId", g.get("requestId").asText());
            m.put("include", true);
            if (g.hasNonNull("recipient")) m.put("recipientId", g.get("recipient").get("id").asLong());
            m.put("clientName", g.get("clientName").asText());
            m.put("address", json.convertValue(g.get("address"), Map.class));
            m.put("orders", String.join(", ", texts(g.get("orders"))));
            m.put("destinationCode", "CVA");
            List<Map<String, Object>> items = new ArrayList<>();
            g.get("types").forEach(t -> items.add(Map.of("type", t.get("name").asText(), "quantity", t.get("quantity").asInt())));
            m.put("items", items);
            groups.add(m);
        }
        Map<String, Object> body = new HashMap<>();
        body.put("senderId", p.get("senderId").asLong());
        body.put("fileKey", p.get("fileKey").asText());
        body.put("fileName", "carga.xlsx");
        body.put("confirm", confirm);
        body.put("groups", groups);
        Res r = call(POST, "/api/guides/import/commit", token, body);
        assertThat(r.status()).as(String.valueOf(r.body())).isEqualTo(200);
        return r.body();
    }

    @Test
    void laFirmaDelChoferNoEsUnCliente() throws Exception {
        String admin = admin();
        long sender = sender(admin, "Remitente firma", route(admin, "FIR-1"));
        String[][] rows = {
            {"Nombre de cliente", "Pedido", "Dirección", "LPN", "Tipo LPN", "Carga", "Ruta"},
            {"CLIENTE UNO", "7001", "CALLE 1, 1, Centro, Jojutla, , Mexico, Morelos, 62900", "OBLPN00_1", "Caja", "CARGA-F", "74"},
            {"22", null, null, null, null, null, null},                         // número de página en la columna del nombre
            {" ", " ", " ", "OBLPN00_2", "Caja", "CARGA-F", " "},              // sigue siendo de CLIENTE UNO
            {"CLIENTE DOS", "7002", "CALLE 2, 2, Centro, Jojutla, , Mexico, Morelos, 62900", "OBLPN00_3", "Atado", "CARGA-F", "74"},
            {" ", " ", "Total de bultos: 3", "6", " ", " ", null},
            {"JUAN PEREZ CHOFER", null, null, null, "Firma", null, null},
            {"Nombre y firma de recibido", null, null, "__________", null, null, null},
        };
        JsonNode p = preview(admin, sender, excel(rows));
        List<String> names = new ArrayList<>();
        p.get("groups").forEach(g -> names.add(g.get("clientName").asText()));
        assertThat(names).containsExactly("CLIENTE DOS", "CLIENTE UNO");
        assertThat(p.get("totalPackages").asInt()).isEqualTo(3);
        assertThat(p.get("declaredPackages").asInt()).isEqualTo(3);

        // Sin «Total de bultos»: el nombre del chofer al final, sin LPN, tampoco es cliente.
        String[][] sinTotal = {
            {"Nombre de cliente", "Pedido", "Dirección", "LPN", "Tipo LPN", "Carga", "Ruta"},
            {"CLIENTE UNO", "7101", "CALLE 1, 1, Centro, Jojutla, , Mexico, Morelos, 62900", "OBLPN00_9", "Caja", "CARGA-G", "74"},
            {"PEDRO LOPEZ RAMIREZ", null, null, null, "X", null, null},
        };
        JsonNode p2 = preview(admin, sender, excel(sinTotal));
        assertThat(p2.get("groups")).hasSize(1);
        assertThat(p2.get("groups").get(0).get("clientName").asText()).isEqualTo("CLIENTE UNO");
    }

    @Test
    void mismaRazonSocialConOtraDireccionEsOtraSucursal() throws Exception {
        String admin = admin();
        long sender = sender(admin, "Remitente sucursales", route(admin, "SUC-1"));
        // En el catálogo ya está la sucursal de Jojutla.
        long jojutla = call(POST, "/api/recipients", admin, Map.of("senderId", sender, "firstName", "REFACCIONARIA LA CADENA", "subRoute", "CVA-03",
                "address", Map.of("street", "AV UNO 10", "city", "Jojutla", "zip", "62900"))).body().get("id").asLong();
        String[][] rows = {
            {"Nombre de cliente", "Pedido", "Dirección", "LPN", "Tipo LPN", "Carga", "Ruta"},
            {"REFACCIONARIA LA CADENA", "8001", "AV UNO, 10, Centro, Jojutla, , Mexico, Morelos, 62900", "L-1", "Caja", "CARGA-S", "74"},
            {"REFACCIONARIA LA CADENA", "8002", "BLVD CUAUHNAHUAC, 55, Centro, Jiutepec, , Mexico, Morelos, 62550", "L-2", "Caja", "CARGA-S", "74"},
            {" ", " ", " ", "L-3", "Atado", "CARGA-S", " "},
            {"REFACCIONARIA LA CADENA", "8003", "AV UNO, 10, Centro, Jojutla, , Mexico, Morelos, 62900", "L-4", "Caja", "CARGA-S", "74"},
        };
        JsonNode groups = preview(admin, sender, excel(rows)).get("groups");
        assertThat(groups).hasSize(2);
        JsonNode a = groups.get(0), b = groups.get(1);
        assertThat(a.get("branch").asInt()).isEqualTo(1);
        assertThat(b.get("branch").asInt()).isEqualTo(2);
        assertThat(a.get("branchCount").asInt()).isEqualTo(2);
        assertThat(a.get("requestId").asText()).isNotEqualTo(b.get("requestId").asText());

        JsonNode jo = a.get("address").get("city").asText().equals("Jojutla") ? a : b;
        JsonNode ji = jo == a ? b : a;
        assertThat(texts(jo.get("orders"))).containsExactly("8001", "8003");
        assertThat(jo.get("packages").asInt()).isEqualTo(2);
        assertThat(jo.get("recipient").get("id").asLong()).isEqualTo(jojutla);          // su sucursal del catálogo
        assertThat(texts(ji.get("orders"))).containsExactly("8002");
        assertThat(ji.get("packages").asInt()).isEqualTo(2);
        assertThat(ji.hasNonNull("recipient")).isFalse();                                // la otra sucursal es nueva
        assertThat(ji.get("suggestions").get(0).get("id").asLong()).isEqualTo(jojutla);

        // Al confirmar se generan dos guías y dos clientes en el catálogo (uno por sucursal).
        JsonNode res = commit(admin, preview(admin, sender, excel(rows)), false);
        assertThat(res.get("created").asInt()).isEqualTo(2);
        JsonNode list = call(GET, "/api/recipients?size=10&senderId=" + sender + "&q=CADENA", admin, null).body();
        assertThat(list.get("content")).hasSize(2);
    }

    @Test
    void foliosAlCerrarElManifiestoYSeReciclanSiSeCancela() throws Exception {
        String admin = admin();
        long routeId = route(admin, "PRV-1");
        long sender = sender(admin, "Prov Auto Todo", routeId);
        String[][] rows = {
            {"Nombre de cliente", "Pedido", "Dirección", "LPN", "Tipo LPN", "Carga", "Ruta"},
            {"ALFA CLIENTE", "9101", "CALLE 1, 1, Centro, Jojutla, , Mexico, Morelos, 62900", "L-1", "Caja", "CARGA-P1", "74"},
            {"BETA CLIENTE", "9102", "CALLE 2, 2, Centro, Jojutla, , Mexico, Morelos, 62900", "L-2", "Caja", "CARGA-P1", "74"},
            {" ", " ", "Total de bultos: 2", null, " ", " ", null},
        };

        // 1) Importar con «confirmar»: guías provisionales (sin folio) en el manifiesto de la ruta.
        JsonNode res = commit(admin, preview(admin, sender, excel(rows)), true);
        assertThat(res.get("created").asInt()).isEqualTo(2);
        assertThat(res.get("manifests")).hasSize(1);
        long manifestId = res.get("manifests").get(0).get("id").asLong();
        long batchId = res.get("batchId").asLong();
        for (JsonNode r : res.get("rows")) assertThat(r.hasNonNull("folio")).isFalse();
        JsonNode man = call(GET, "/api/manifests/" + manifestId, admin, null).body();
        assertThat(man.get("entries")).hasSize(2);
        String est1 = man.get("entries").get(0).get("estimatedFolio").asText();
        assertThat(man.get("entries").get(0).get("provisional").asBoolean()).isTrue();
        assertThat(texts(man.get("allowedActions"))).contains("ADD_GUIDE", "DISCARD_PROVISIONAL");
        // Una guía provisional no se confirma suelta (rompería el consecutivo del manifiesto).
        long g1 = man.get("entries").get(0).get("guideId").asLong();
        assertThat(call(POST, "/api/guides/" + g1 + "/confirm", admin, null).body().get("code").asText()).isEqualTo("PROVISIONAL_GUIDE");

        // 2) Cancelar la importación: salen del manifiesto, se cancelan y NO consumen folio.
        Res discard = call(POST, "/api/guides/import/batches/" + batchId + "/discard", admin, null);
        assertThat(discard.status()).as(String.valueOf(discard.body())).isEqualTo(200);
        assertThat(discard.body().get("discarded").asInt()).isEqualTo(2);
        assertThat(call(GET, "/api/guides/" + g1, admin, null).body().get("status").asText()).isEqualTo("CANCELADA");
        assertThat(call(GET, "/api/manifests/" + manifestId, admin, null).body().get("entries")).isEmpty();

        // 3) Se vuelve a importar el mismo archivo (no se toma como «ya generado») y se agrega una guía extemporánea.
        JsonNode again = preview(admin, sender, excel(rows));
        for (JsonNode g : again.get("groups")) assertThat(g.hasNonNull("existingFolio")).isFalse();
        res = commit(admin, again, true);
        assertThat(res.get("manifests").get(0).get("id").asLong()).isEqualTo(manifestId);

        Map<String, Object> manual = new HashMap<>(guideBody("CLIENTE EXTEMPORANEO", false));
        manual.put("senderId", sender);
        manual.put("clientRequestId", UUID.randomUUID().toString());
        manual.put("manifestId", manifestId);
        manual.put("shipping", Map.of("destinationCode", "CVA"));
        Res extra = call(POST, "/api/guides", admin, manual);
        assertThat(extra.status()).as(String.valueOf(extra.body())).isEqualTo(201);
        assertThat(extra.body().get("manifest").get("id").asLong()).isEqualTo(manifestId);
        assertThat(extra.body().hasNonNull("folio")).isFalse();
        assertThat(extra.body().get("allowedActions").toString()).doesNotContain("\"CONFIRM\"");

        // Mientras tanto otra guía del mismo remitente se confirma por fuera: toma el siguiente número.
        Map<String, Object> outside = new HashMap<>(guideBody("CLIENTE SUELTO", true));
        outside.put("senderId", sender);
        outside.put("shipping", Map.of("destinationCode", "CVA"));
        Res suelta = call(POST, "/api/guides", admin, outside);
        assertThat(suelta.status()).as(String.valueOf(suelta.body())).isEqualTo(201);
        String folioSuelta = suelta.body().get("folio").asText();
        assertThat(folioSuelta).isEqualTo(est1);   // el número que no se usó al cancelar se recicla

        // 4) Cerrar (confirmar) el manifiesto: los folios se asignan seguidos, en el orden del manifiesto.
        man = call(GET, "/api/manifests/" + manifestId, admin, null).body();
        Res closed = call(POST, "/api/manifests/" + manifestId + "/close?version=" + man.get("version").asLong(), admin, null);
        assertThat(closed.status()).as(String.valueOf(closed.body())).isEqualTo(200);
        List<Long> folios = new ArrayList<>();
        for (JsonNode e : closed.body().get("entries")) {
            if (!e.get("active").asBoolean()) continue;
            assertThat(e.get("provisional").asBoolean()).isFalse();
            if (e.get("guideId").asLong() == suelta.body().get("id").asLong()) continue; // la suelta también entró a la ruta
            folios.add(Long.parseLong(e.get("folio").asText().replaceAll("\\D", "")));
        }
        assertThat(folios).hasSize(3);
        assertThat(folios.get(1)).isEqualTo(folios.get(0) + 1);
        assertThat(folios.get(2)).isEqualTo(folios.get(1) + 1);
        assertThat(folios.get(0)).isEqualTo(Long.parseLong(folioSuelta.replaceAll("\\D", "")) + 1);
        JsonNode extraGuide = call(GET, "/api/guides/" + extra.body().get("id").asLong(), admin, null).body();
        assertThat(extraGuide.get("status").asText()).isEqualTo("LISTA_SALIDA");
        // La extemporánea toma el último número del bloque del manifiesto.
        assertThat(Long.parseLong(extraGuide.get("folio").asText().replaceAll("\\D", ""))).isEqualTo(folios.get(2));
    }

    @Test
    void descartarProvisionalesDesdeElManifiesto() throws Exception {
        String admin = admin();
        long sender = sender(admin, "Prov descarte", route(admin, "PRV-2"));
        String[][] rows = {
            {"Nombre de cliente", "Pedido", "Dirección", "LPN", "Tipo LPN", "Carga", "Ruta"},
            {"GAMA CLIENTE", "9201", "CALLE 3, 3, Centro, Jojutla, , Mexico, Morelos, 62900", "L-1", "Caja", "CARGA-P2", "74"},
        };
        JsonNode res = commit(admin, preview(admin, sender, excel(rows)), true);
        long manifestId = res.get("manifests").get(0).get("id").asLong();
        JsonNode man = call(GET, "/api/manifests/" + manifestId, admin, null).body();
        Res d = call(POST, "/api/manifests/" + manifestId + "/provisional/discard", admin, Map.of("reason", "Se canceló la carga", "version", man.get("version").asLong()));
        assertThat(d.status()).as(String.valueOf(d.body())).isEqualTo(200);
        assertThat(d.body().get("entries")).isEmpty();
        assertThat(texts(d.body().get("allowedActions"))).doesNotContain("DISCARD_PROVISIONAL");
    }

    private static List<String> texts(JsonNode arr) {
        List<String> out = new ArrayList<>();
        arr.forEach(n -> out.add(n.asText()));
        return out;
    }
}
