package mx.salter.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.HttpMethod.GET;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.PdfTextExtractor;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import mx.salter.api.guide.ReportRows;
import mx.salter.api.preparation.PreparationService;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;

/**
 * «Chofer (nuevo) / Embarcador»: el pie de firmas del reporte de Auto Todo se imprime en cualquier página y los LPN que
 * le siguen son del cliente anterior. Archivo representativo, con la forma de los renglones vistos en producción.
 */
class FirmasDelReporteTest extends IntegrationTestBase {
    @Autowired JdbcTemplate db;
    @Autowired PreparationService preparations;

    private static final String[] HEAD = {"Nombre de cliente", "Pedido", "Dirección", "LPN", "Tipo LPN", "Carga", "Ruta"};
    private static final String LINE = "_______________________________________";

    private static String[] c(String name, String order, String address, String lpn, String type) {
        return new String[] {name, order, address, lpn, type, lpn == null ? null : "OBSH-1", name == null || lpn == null ? null : "74"};
    }

    private static String[] pk(String lpn, String type) {
        return c(null, null, null, lpn, type);
    }

    /** 7 guías (6 clientes, uno con dos sucursales), 8 pedidos y 18 bultos; {@code n} separa pedidos y LPN entre pruebas. */
    private static List<String[]> reporte(int n) {
        String o = String.valueOf(8900 + n), l = "OBLPN00_" + n;
        return List.of(HEAD,
                c("ALBA PRUEBA UNO", o + "001", "CALLE UNO 1, , Centro, Cuautla, , Mexico, Morelos, 62740", l + "01", "Caja"),
                pk(l + "02", "Atado"),
                c("LINO PRUEBA DOS", o + "002", "CALLE DOS, 2, Centro, Jojutla, ,", l + "03", "Caja"),
                // La firma parte la página a media entrega: ni «Chofer» es cliente ni los LPN 04 y 05 son suyos.
                new String[] {LINE, "________________________________", null, null, null, null, null},
                new String[] {"Chofer", "Embarcador", null, null, null, null, null},
                HEAD,
                new String[] {null, null, "Mexico, Morelos, 62900", null, null, null, null},
                pk(l + "04", "Caja"),
                pk(l + "05", "Caja"),
                // Nombre en dos líneas: la segunda no es otro cliente.
                c("MARIO PRUEBA", o + "003", "CALLE TRES 3, , Centro, Taxco, , Mexico, Guerrero, 40200", l + "06", "Caja"),
                new String[] {"TRESREFACCIONARIA EJEMPLO", null, null, null, null, null, null},
                pk(l + "07", "Atado"),
                // Clientes legítimos con palabras operativas en el nombre.
                c("REFACCIONARIA EL CHOFER", o + "004", "CALLE CUATRO 4, , Centro, Iguala, , Mexico, Guerrero, 40000", l + "08", "Caja"),
                c("TRANSPORTISTA Y OPERADOR UNIDOS SA", o + "005", "REFORMA 1, , Centro, Cuautla, , Mexico, Morelos, 62740", l + "09", "Caja"),
                pk(l + "10", "Caja"),
                // Firma impresa encima de un bulto, y totales, notas y página sueltos.
                c(LINE, "________________", null, l + "11", "Caja"),
                new String[] {"Subtotal", "11", null, null, null, null, null},
                new String[] {"Observaciones: frágil", null, null, null, null, null, null},
                new String[] {"Responsable de embarque", "Recibido", "Firma", null, "Sello", null, null},
                new String[] {"JUAN PEREZ RAMIREZ", "Embarcador", null, null, null, null, null},
                new String[] {null, null, "Total de bultos: 11", null, null, null, null},
                HEAD,
                c("REFACCIONES NORTE", o + "006", "JUAREZ 10, , Centro, Jojutla, , Mexico, Morelos, 62900", l + "12", "Caja"),
                c("REFACCIONES NORTE", o + "007", "REFORMA 200, , Del Valle, Cuautla, , Mexico, Morelos, 62740", l + "13", "Caja"),
                pk(l + "14", "Caja"),
                c("REFACCIONES NORTE", o + "008", "JUAREZ 10, , Centro, Jojutla, , Mexico, Morelos, 62900", l + "15", "Atado"),
                pk(l + "16", "Caja"), pk(l + "17", "Caja"), pk(l + "18", "Caja"),
                new String[] {null, null, "Total de bultos: 7", null, null, null, null},
                new String[] {"Chofer", "Embarcador", null, null, "Firma", null, null},
                new String[] {"PEDRO LOPEZ", "12345", null, null, "X", null, null});
    }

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

    private JsonNode upload(String path, String token, long sender, List<String[]> rows) throws Exception {
        var res = mvc.perform(multipart(path).file(new MockMultipartFile("file", "74 new.xlsx", "application/octet-stream", excel(rows)))
                .param("senderId", String.valueOf(sender)).header("Authorization", "Bearer " + token).header("X-Requested-With", "test"))
                .andReturn().getResponse();
        assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(200);
        return json.readTree(res.getContentAsByteArray());
    }

    private long sender(String admin, String code) throws Exception {
        long route = call(POST, "/api/shipping-routes", admin, Map.of("code", code, "name", "Ruta " + code)).body().get("id").asLong();
        return call(POST, "/api/senders", admin, Map.of("name", "Firmas " + code, "kind", "EMPRESA", "plazaCode", "PBA", "defaultShippingRouteId", route))
                .body().get("id").asLong();
    }

    private JsonNode ok(Res r) {
        assertThat(r.status()).as(String.valueOf(r.body())).isEqualTo(200);
        return r.body();
    }

    private static List<String> texts(Iterable<JsonNode> rows, String field) {
        List<String> out = new ArrayList<>();
        rows.forEach(r -> out.add(r.path(field).asText()));
        return out;
    }

    private static JsonNode find(JsonNode rows, String name) {
        for (JsonNode r : rows) if (r.get("clientName").asText().equals(name)) return r;
        throw new AssertionError(name + " no está en " + texts(rows, "clientName"));
    }

    private static int pieces(JsonNode row) {
        int n = 0;
        for (JsonNode i : row.get("items")) n += i.get("quantity").asInt();
        return n;
    }

    private static final List<String> CLIENTS = List.of("ALBA PRUEBA UNO", "LINO PRUEBA DOS", "MARIO PRUEBA TRESREFACCIONARIA EJEMPLO",
            "REFACCIONARIA EL CHOFER", "REFACCIONES NORTE", "REFACCIONES NORTE", "TRANSPORTISTA Y OPERADOR UNIDOS SA");

    @Test
    void deExcelAFoliosSinChoferNiEmbarcador() throws Exception {
        String admin = admin();
        long sender = sender(admin, "FR1");
        JsonNode p = upload("/api/preparations/import", admin, sender, reporte(1)).get("current");
        String base = "/api/preparations/" + p.get("id").asLong();
        JsonNode rows = p.get("rows");
        assertThat(texts(rows, "clientName")).containsExactlyElementsOf(CLIENTS);
        assertThat(rows.toString()).doesNotContain("Embarcador").doesNotContain("____");
        // Los bultos que siguen a la firma son del cliente anterior; el domicilio partido se completa
        JsonNode lino = find(rows, "LINO PRUEBA DOS");
        assertThat(texts(lino.get("packages"), "lpn")).containsExactly("OBLPN00_103", "OBLPN00_104", "OBLPN00_105");
        assertThat(texts(lino.get("packages"), "order")).containsOnly("8901002");
        assertThat(lino.get("address").get("zip").asText()).isEqualTo("62900");
        assertThat(pieces(find(rows, "MARIO PRUEBA TRESREFACCIONARIA EJEMPLO"))).isEqualTo(2);
        assertThat(pieces(find(rows, "TRANSPORTISTA Y OPERADOR UNIDOS SA"))).isEqualTo(3);
        // Sucursales separadas por dirección, con sus pedidos
        assertThat(texts(rows, "orders")).contains("8901006, 8901008", "8901007");
        // 7 guías, 8 pedidos, 18 piezas; el archivo declara 11 + 7
        assertThat(p.get("totals").get("total").toString()).isEqualTo("{\"guides\":7,\"orders\":8,\"pieces\":18}");
        assertThat(p.get("declaredPackages").asInt()).isEqualTo(18);
        assertThat(p.get("ignoredRows").toString()).contains("Chofer Embarcador", "PEDRO LOPEZ", "Subtotal");

        // Guía a mano + resumen Excel y PDF con los mismos datos
        p = ok(call(POST, base + "/rows", admin, Map.of("version", p.get("version").asLong(), "requestId", UUID.randomUUID().toString(),
                "clientName", "MOSTRADOR", "address", Map.of("street", "Hidalgo 5", "city", "Jojutla", "state", "Morelos", "zip", "62900"),
                "orders", "990001", "items", List.of(Map.of("type", "Caja", "quantity", 2)))));
        p = ok(call(org.springframework.http.HttpMethod.PUT, base, admin,
                Map.of("version", p.get("version").asLong(), "defaultDestination", "CVA", "keepLpn", true, "notesFromFile", true)));
        List<Map<String, Object>> summary = new ArrayList<>();
        for (JsonNode r : p.get("rows")) {
            summary.add(new HashMap<>(Map.of("clientName", r.get("clientName").asText(), "orders", r.get("orders").asText(), "newClient", true,
                    "items", json.convertValue(r.get("items"), List.class))));
        }
        byte[] req = json.writeValueAsBytes(Map.of("senderId", sender, "fileName", "74 new.xlsx", "declaredPackages", 18, "excludedPieces", 0, "rows", summary));
        List<String> names = new ArrayList<>(CLIENTS);
        names.add("MOSTRADOR");
        try (XSSFWorkbook wb = new XSSFWorkbook(new ByteArrayInputStream(summary(admin, req, "XLSX")))) {
            List<String> clients = new ArrayList<>();
            for (Row r : wb.getSheetAt(0)) {
                if (r.getCell(0) == null || r.getCell(0).getCellType() != CellType.NUMERIC) continue;
                clients.add(r.getCell(2).getStringCellValue().replace(" (nuevo)", ""));
                assertThat(r.getCell(3).getStringCellValue()).matches("[\\d, ]+");
            }
            assertThat(clients).containsExactlyElementsOf(names);
        }
        PdfReader pdf = new PdfReader(summary(admin, req, "PDF"));
        String text = "";
        for (int i = 1; i <= pdf.getNumberOfPages(); i++) text += new PdfTextExtractor(pdf).getTextFromPage(i);
        assertThat(text).contains("Detalle (8 guías)", "ALBA PRUEBA", "MOSTRADOR").doesNotContain("Embarcador").doesNotContain("Chofer (nuevo)");

        // Confirmar: 8 guías con folios seguidos y sólo clientes reales en el catálogo
        JsonNode done = ok(call(POST, base + "/confirm", admin, Map.of("version", p.get("version").asLong(), "assignFolios", true)));
        List<Integer> folios = texts(done.get("rows"), "folio").stream().map(f -> Integer.parseInt(f.replaceAll("\\D", ""))).toList();
        assertThat(folios).containsExactly(1, 2, 3, 4, 5, 6, 7, 8);
        assertThat(db.queryForObject("select count(*) from guides where sender_id = ?", Integer.class, sender)).isEqualTo(8);
        assertThat(db.queryForObject("select count(*) from recipients where sender_id = ?", Integer.class, sender)).isEqualTo(8);
        JsonNode m = ok(call(GET, "/api/manifests/" + done.get("manifest").get("id").asLong(), admin, null));
        assertThat(m.get("review").get("excel").toString()).isEqualTo("{\"guides\":7,\"orders\":8,\"pieces\":18}");
        assertThat(m.get("review").get("batches").get(0).get("difference").asInt()).isZero();
        assertThat(m.toString()).doesNotContain("Embarcador");
    }

    private byte[] summary(String token, byte[] body, String format) throws Exception {
        MockHttpServletResponse r = mvc.perform(post("/api/guides/import/summary?format=" + format).header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse();
        assertThat(r.getStatus()).isEqualTo(200);
        return r.getContentAsByteArray();
    }

    /** Deja la preparación como la guardaba la versión anterior: «Chofer | Embarcador» con los LPN 04 y 05 de LINO. */
    private void comoAntes(JsonNode p, int n) throws Exception {
        ObjectNode lino = find(p.get("rows"), "LINO PRUEBA DOS").deepCopy();
        long id = lino.get("id").asLong();
        String one = "[{\"type\":\"Caja\",\"quantity\":1}]", types = "[{\"name\":\"Caja\",\"quantity\":1}]";
        db.update("update manifest_preparation_rows set data = data || jsonb_build_object('items', ?::jsonb, 'packages', jsonb_build_array(data->'packages'->0)), "
                + "origin = origin || jsonb_build_object('pieces', 1, 'types', ?::jsonb) where id = ?", one, types, id);
        String l = "OBLPN00_" + n;
        db.update("insert into manifest_preparation_rows (preparation_id, request_id, position, source, data, origin) values (?, ?, 99, 'EXCEL', ?::jsonb, ?::jsonb)",
                p.get("id").asLong(), UUID.randomUUID(),
                "{\"clientName\":\"Chofer\",\"address\":{},\"orders\":\"Embarcador\",\"items\":[{\"type\":\"Caja\",\"quantity\":2}],\"packages\":[{\"lpn\":\"" + l
                        + "04\",\"type\":\"Caja\",\"order\":\"Embarcador\"},{\"lpn\":\"" + l + "05\",\"type\":\"Caja\",\"order\":\"Embarcador\"}],\"allowDuplicateOrder\":false}",
                "{\"pieces\":2,\"types\":[{\"name\":\"Caja\",\"quantity\":2}],\"orders\":[\"Embarcador\"],\"addressText\":\"\",\"suggestionIds\":[],\"branchCount\":1,\"warnings\":[]}");
    }

    @Test
    void lasPreparacionesYaGuardadasSeCorrigenSinPerderBultos() throws Exception {
        String admin = admin();
        long sender = sender(admin, "FR2");
        JsonNode p = upload("/api/preparations/import", admin, sender, reporte(2)).get("current");
        long id = p.get("id").asLong();
        comoAntes(p, 2);
        assertThat(texts(ok(call(GET, "/api/preparations/" + id, admin, null)).get("rows"), "clientName")).contains("Chofer");
        // Guardar otra vez el renglón falso como guía está prohibido aunque lo mande una pantalla vieja
        Res direct = call(POST, "/api/guides/import/commit", admin, Map.of("senderId", sender, "fileKey", "X", "confirm", false, "groups", List.of(
                Map.of("requestId", UUID.randomUUID().toString(), "include", true, "clientName", "Chofer", "orders", "Embarcador", "items", List.of(Map.of("type", "Caja", "quantity", 1))))));
        assertThat(direct.body().get("rejected").asInt()).isEqualTo(1);

        // 1) Al arrancar el servidor: desaparece de guías y totales, se audita y no se puede generar con bultos sueltos
        assertThat(preparations.repairMisread()).isEqualTo(1);
        assertThat(preparations.repairMisread()).isZero();
        JsonNode fixed = ok(call(GET, "/api/preparations/" + id, admin, null));
        assertThat(texts(fixed.get("rows"), "clientName")).containsExactlyElementsOf(CLIENTS);
        assertThat(fixed.get("totals").get("total").get("pieces").asInt()).isEqualTo(16);
        assertThat(fixed.get("ignoredRows").toString()).contains("OBLPN00_204", "OBLPN00_205");
        assertThat(db.queryForObject("select count(*) from audit_log where action = 'PREPARATION_CORRECTED' and entity_id = ?", Integer.class, String.valueOf(id))).isEqualTo(1);
        Res no = call(POST, "/api/preparations/" + id + "/confirm", admin, Map.of("version", fixed.get("version").asLong(), "assignFolios", true));
        assertThat(no.body().get("code").asText()).isEqualTo("REUPLOAD_REQUIRED");

        // 2) Volver a subir el archivo devuelve los dos bultos a su cliente, en la misma preparación
        JsonNode again = upload("/api/preparations/import", admin, sender, reporte(2));
        assertThat(again.get("current").get("id").asLong()).isEqualTo(id);
        assertThat(pieces(find(again.get("current").get("rows"), "LINO PRUEBA DOS"))).isEqualTo(3);
        assertThat(again.get("current").get("totals").get("total").toString()).isEqualTo("{\"guides\":7,\"orders\":8,\"pieces\":18}");
        assertThat(again.get("current").get("ignoredRows").toString()).doesNotContain("\"reupload\":true");
    }

    @Test
    void volverASubirElArchivoCorrigeLaLecturaAnterior() throws Exception {
        String admin = admin();
        long sender = sender(admin, "FR3");
        JsonNode p = upload("/api/preparations/import", admin, sender, reporte(3)).get("current");
        comoAntes(p, 3);
        // Nombre leído a medias, con otro identificador
        db.update("update manifest_preparation_rows set request_id = ?, data = data || '{\"clientName\":\"MARIO PRUEBA\",\"notes\":\"Tocar timbre\"}'::jsonb where id = ?",
                UUID.randomUUID(), find(p.get("rows"), "MARIO PRUEBA TRESREFACCIONARIA EJEMPLO").get("id").asLong());
        JsonNode again = upload("/api/preparations/import", admin, sender, reporte(3));
        assertThat(again.get("messages").toString()).contains("«Chofer» no era un cliente");
        JsonNode rows = again.get("current").get("rows");
        assertThat(texts(rows, "clientName")).containsExactlyInAnyOrderElementsOf(CLIENTS);
        assertThat(pieces(find(rows, "LINO PRUEBA DOS"))).isEqualTo(3);
        assertThat(find(rows, "MARIO PRUEBA TRESREFACCIONARIA EJEMPLO").get("notes").asText()).isEqualTo("Tocar timbre");
        assertThat(again.get("current").get("totals").get("total").get("pieces").asInt()).isEqualTo(18);
    }

    @Test
    void otrosFormatosConservanPedidosAlfanumericos() throws Exception {
        String admin = admin();
        long sender = sender(admin, "FR4");
        JsonNode g = upload("/api/guides/import/preview", admin, sender, List.of(
                new String[] {"Cliente", "Pedido", "Dirección", "Tipo"},
                new String[] {"TALLER UNO", "PED-A1", "CALLE 1, 1, Centro, Jojutla, , Mexico, Morelos, 62900", "Caja"},
                new String[] {"Chofer", "Embarcador", null, "Firma"},
                new String[] {"Cliente", "Pedido", "Dirección", "Tipo"},
                new String[] {"TALLER DOS", "WEB/77B", "CALLE 2, 2, Centro, Jojutla, , Mexico, Morelos, 62900", "Sobre"})).get("groups");
        assertThat(texts(g, "clientName")).containsExactly("TALLER DOS", "TALLER UNO");
        assertThat(g.get(0).get("orders").get(0).asText()).isEqualTo("WEB/77B");
    }

    @Test
    void rotulosYPedidos() {
        assertThat(List.of("Chofer", "EMBARCADOR", "Firma:", "Chofer: Juan Pérez", "Nombre del operador", "Responsable de embarque", "Total 59",
                "Subtotales", "Recibido por", "____", "Página 3 de 5")).allMatch(ReportRows::isLabel);
        assertThat(List.of("REFACCIONARIA EL CHOFER", "JUAN PEREZ", "TOTAL PARTS SA", "TALLER EL OPERADOR", "1234567", "")).noneMatch(ReportRows::isLabel);
        assertThat(ReportRows.isOrder("1234567", true)).isTrue();
        assertThat(ReportRows.isOrder("Embarcador", true)).isFalse();
        assertThat(ReportRows.isOrder("PED-A1", true)).isFalse();
        assertThat(ReportRows.isOrder("PED-A1", false)).isTrue();
        assertThat(ReportRows.isOrder("Embarcador", false)).isFalse();
    }
}
