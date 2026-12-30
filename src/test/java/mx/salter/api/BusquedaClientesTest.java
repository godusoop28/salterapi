package mx.salter.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;

/** Guía manual con un cliente del catálogo: se encuentra, se distingue su sucursal y no se duplica. */
class BusquedaClientesTest extends IntegrationTestBase {
    @Autowired JdbcTemplate db;

    private long client(String admin, long sender, String code, String name, String street, String city, String zip, String sub) throws Exception {
        Res r = call(POST, "/api/recipients", admin, Map.of("senderId", sender, "clientCode", code, "firstName", name, "route", "74", "subRoute", sub,
                "address", Map.of("street", street, "neighborhood", "Centro", "city", city, "state", "Guerrero", "zip", zip), "allowProbableDuplicate", true));
        assertThat(r.status()).as(String.valueOf(r.body())).isEqualTo(201);
        return r.body().get("id").asLong();
    }

    private JsonNode search(String token, String q) throws Exception {
        Res r = call(GET, "/api/recipients?size=20&q=" + q, token, null);
        assertThat(r.status()).isEqualTo(200);
        return r.body().get("content");
    }

    private static List<Long> ids(JsonNode list) {
        return list.findValues("id").stream().map(JsonNode::asLong).toList();
    }

    private JsonNode ok(Res r) {
        assertThat(r.status()).as(String.valueOf(r.body())).isEqualTo(200);
        return r.body();
    }

    private static byte[] excel() throws Exception {
        String[][] rows = {{"Nombre de cliente", "Pedido", "Dirección", "LPN", "Tipo LPN", "Carga", "Ruta"},
                {"CLIENTE DEL ARCHIVO", "710001", "CALLE 1, 101, Centro, Jojutla, , Mexico, Morelos, 62900", "L-1", "Caja", "CARGA-B", "74"}};
        try (XSSFWorkbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            var s = wb.createSheet("Hoja1");
            for (int i = 0; i < rows.length; i++) {
                Row r = s.createRow(i);
                for (int j = 0; j < rows[i].length; j++) r.createCell(j).setCellValue(rows[i][j]);
            }
            wb.write(out);
            return out.toByteArray();
        }
    }

    private static Map<String, Object> row(JsonNode p, String name, String street, String zip, String order, Long recipientId, Long branchOfId) {
        Map<String, Object> m = new HashMap<>(Map.of("version", p.get("version").asLong(), "requestId", UUID.randomUUID().toString(), "clientName", name,
                "address", Map.of("street", street, "city", "Chilpancingo", "state", "Guerrero", "zip", zip), "orders", order,
                "destinationCode", "GRO", "items", List.of(Map.of("type", "Caja", "quantity", 3))));
        if (recipientId != null) m.put("recipientId", recipientId);
        if (branchOfId != null) m.put("branchOfId", branchOfId);
        return m;
    }

    @Test
    void encuentraSinAcentosTodasLasSucursalesYSoloLasDelRemitente() throws Exception {
        String admin = admin();
        long s = createSender(admin, "Busqueda Uno"), otro = createSender(admin, "Busqueda Dos");
        long centro = client(admin, s, "4864", "CHÁVEZ GONZÁLEZ WILLIAMS", "Blvd 1 de Marzo 5", "Chilpancingo", "39000", "GRO-04");
        long norte = client(admin, s, "4864", "CHÁVEZ GONZÁLEZ WILLIAMS", "Av. Norte 80", "Acapulco", "39300", "GRO-01");
        long sa = client(admin, s, "77", "REFACCIONES DEL SUR S.A. DE C.V.", "Hidalgo 3", "Iguala", "40000", "GRO-05");
        long porCalle = client(admin, s, "88", "ABARROTES LUNA", "Chavez Gonzalez 14", "Taxco", "40200", "GRO-06");
        long ajeno = client(admin, otro, "4864", "CHAVEZ GONZALEZ AJENO", "Juarez 1", "Taxco", "40200", "GRO-06");
        String token = user(admin, "REMITENTE", s, null);

        for (String q : List.of("chavez gonzalez", "  CHÁVEZ   gonz ", "Gonzalez Chavez")) {
            // Primero por nombre; el que sólo coincide por la calle queda al final
            assertThat(ids(search(token, q))).as(q).containsExactly(centro, norte, porCalle);
        }
        assertThat(ids(search(token, "4864"))).containsExactly(centro, norte);
        assertThat(ids(search(token, "refacciones sur sa de cv"))).containsExactly(sa);
        assertThat(ids(search(token, "REFACCIONES DEL SUR S.A."))).containsExactly(sa);
        assertThat(search(token, "no existe nadie asi")).isEmpty();
        assertThat(call(GET, "/api/recipients?q=chavez&senderId=" + otro, token, null).status()).isIn(403, 404);
        assertThat(call(GET, "/api/recipients/" + ajeno, token, null).status()).isEqualTo(403);
        // Página por página no se repite ni se pierde ninguna sucursal
        assertThat(ids(call(GET, "/api/recipients?q=chavez&size=1&page=1", token, null).body().get("content"))).containsExactly(norte);
    }

    @Test
    void avisaSiElClienteYaExisteAunqueSeEscribaDistinto() throws Exception {
        String admin = admin();
        long s = createSender(admin, "Busqueda Tres");
        long id = client(admin, s, "4864", "CHAVEZ GONZALEZ WILLIAMS", "Avenida Juárez No. 10", "Chilpancingo", "39000", "GRO-04");
        JsonNode same = ok(call(POST, "/api/recipients/check-duplicates", admin, Map.of("senderId", s, "firstName", "Williams Chávez González", "street", "AV. JUAREZ 10", "zip", "39000")));
        assertThat(same.get("exactDuplicate").asBoolean()).isTrue();
        assertThat(same.get("matches").get(0).get("recipientId").asLong()).isEqualTo(id);
        assertThat(same.get("matches").get(0).get("address").asText()).contains("Avenida Juárez No. 10", "39000");
        JsonNode branch = ok(call(POST, "/api/recipients/check-duplicates", admin, Map.of("senderId", s, "firstName", "chavez gonzalez williams", "street", "Morelos 99", "zip", "39300")));
        assertThat(branch.get("exactDuplicate").asBoolean()).isFalse();
        assertThat(branch.get("matches").get(0).get("sameName").asBoolean()).isTrue();
        assertThat(branch.get("matches").get(0).get("similarAddress").asBoolean()).isFalse();
        assertThat(ok(call(POST, "/api/recipients/check-duplicates", admin, Map.of("senderId", s, "firstName", "Otro Cliente", "street", "Morelos 99", "zip", "39300"))).get("matches")).isEmpty();
    }

    @Test
    void guiaManualUsaElClienteExistenteYLaSucursalNuevaConservaSuNumero() throws Exception {
        String admin = admin();
        long route = call(POST, "/api/shipping-routes", admin, Map.of("code", "BC1", "name", "Ruta BC1")).body().get("id").asLong();
        long s = call(POST, "/api/senders", admin, Map.of("name", "Busqueda Cuatro", "kind", "EMPRESA", "plazaCode", "PBA", "defaultShippingRouteId", route)).body().get("id").asLong();
        long otro = createSender(admin, "Busqueda Cinco");
        long ajeno = client(admin, otro, "9", "CLIENTE AJENO", "Juarez 1", "Taxco", "40200", "GRO-06");
        long centro = client(admin, s, "4864", "CHAVEZ GONZALEZ WILLIAMS", "Blvd 1 de Marzo 5", "Chilpancingo", "39000", "GRO-04");
        var up = mvc.perform(multipart("/api/preparations/import").file(new MockMultipartFile("file", "c.xlsx", "application/octet-stream", excel()))
                .param("senderId", String.valueOf(s)).header("Authorization", "Bearer " + admin).header("X-Requested-With", "test")).andReturn().getResponse();
        JsonNode p = json.readTree(up.getContentAsByteArray()).get("current");
        String rows = "/api/preparations/" + p.get("id").asLong() + "/rows";

        assertThat(call(POST, rows, admin, row(p, "X", "Uno 1", "39000", "B0", ajeno, null)).status()).isEqualTo(422);
        assertThat(call(POST, rows, admin, row(p, "X", "Uno 1", "39000", "B0", null, ajeno)).status()).isEqualTo(422);
        p = ok(call(POST, rows, admin, row(p, "CHAVEZ GONZALEZ WILLIAMS", "Blvd 1 de Marzo 5", "39000", "BC7001", centro, null)));
        p = ok(call(POST, rows, admin, row(p, "CHAVEZ GONZALEZ WILLIAMS", "Av. Norte 80", "39300", "BC7002", null, centro)));
        // Capturado como nuevo, pero es el mismo cliente y domicilio
        p = ok(call(POST, rows, admin, row(p, "Williams Chávez González", "BOULEVARD 1 DE MARZO 5", "39000", "BC7003", null, null)));
        assertThat(db.queryForObject("select count(*) from recipients where sender_id = ?", Integer.class, s)).isEqualTo(1);

        // Se recupera igual y sin folios
        p = ok(call(GET, "/api/preparations/" + p.get("id").asLong(), admin, null));
        assertThat(p.get("totals").get("total").get("guides").asInt()).isEqualTo(4);
        assertThat(p.get("rows").get(1).get("recipient").get("address").get("street").asText()).isEqualTo("Blvd 1 de Marzo 5");
        assertThat(p.get("rows").get(2).get("branchOfId").asLong()).isEqualTo(centro);
        assertThat(db.queryForObject("select count(*) from guides where sender_id = ?", Integer.class, s)).isZero();

        p = ok(call(org.springframework.http.HttpMethod.PUT, "/api/preparations/" + p.get("id").asLong(), admin,
                Map.of("version", p.get("version").asLong(), "defaultDestination", "GRO", "keepLpn", true, "notesFromFile", true)));
        JsonNode done = ok(call(POST, "/api/preparations/" + p.get("id").asLong() + "/confirm", admin, Map.of("version", p.get("version").asLong(), "assignFolios", true)));
        JsonNode r = done.get("rows");
        assertThat(r.get(1).get("recipientId").asLong()).isEqualTo(centro);
        assertThat(r.get(3).get("recipientId").asLong()).isEqualTo(centro);
        long nueva = r.get(2).get("recipientId").asLong();
        assertThat(nueva).isNotEqualTo(centro);
        assertThat(db.queryForObject("select client_code from recipients where id = ?", String.class, nueva)).isEqualTo("4864");
        // Catálogo: el que ya estaba, su sucursal nueva y el cliente del archivo
        assertThat(db.queryForObject("select count(*) from recipients where sender_id = ?", Integer.class, s)).isEqualTo(3);
        assertThat(db.queryForObject("select recipient_id from guides where id = ?", Long.class, r.get(1).get("guideId").asLong())).isEqualTo(centro);
    }

    @Test
    void codigoPostalDaMunicipioEstadoYColonias() throws Exception {
        String admin = admin();
        JsonNode j = ok(call(GET, "/api/postal-codes/62900", admin, null));
        assertThat(List.of(j.get("city").asText(), j.get("state").asText())).containsExactly("Jojutla", "Morelos");
        assertThat(j.get("neighborhoods").toString()).contains("Benito Juárez", "Cuauhtémoc");
        assertThat(ok(call(GET, "/api/postal-codes/06600", admin, null)).get("state").asText()).isEqualTo("Ciudad de México");
        assertThat(ok(call(GET, "/api/postal-codes/00000", admin, null)).get("found").asBoolean()).isFalse();
        assertThat(call(GET, "/api/postal-codes/12", admin, null).status()).isEqualTo(400);
        assertThat(call(GET, "/api/postal-codes/62900", null, null).status()).isEqualTo(401);
    }
}
