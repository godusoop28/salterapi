package mx.salter.api.catalog;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import mx.salter.api.common.ApiException;
import org.springframework.core.io.ClassPathResource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Autollenado de direcciones por código postal. Datos de GeoNames (geonames.org, licencia CC BY 4.0), incluidos en la
 * aplicación: no depende de un servicio externo. El catálogo de Correos de México no se usa porque prohíbe redistribuirlo.
 * Es una ayuda de captura: puede faltar algún C.P. o colonia y nunca impide escribir otra cosa.
 */
@RestController
@RequestMapping("/api/postal-codes")
@Tag(name = "Catálogos y configuración")
public class PostalCodeController {
    private static final String FILE = "data/codigos-postales-mx.txt.gz";
    /** C.P. → "municipio|estado|colonia;colonia…". Se lee la primera vez que se consulta. */
    private volatile Map<String, String> codes;

    public record PostalCodeDto(String zip, boolean found, String city, String state, List<String> neighborhoods) {}

    @GetMapping("/{zip}")
    @Operation(summary = "Municipio, estado y colonias de un código postal ({@code found=false} si no se conoce).")
    public PostalCodeDto get(@PathVariable String zip) {
        if (!zip.matches("\\d{5}")) throw ApiException.badRequest("INVALID_ZIP", "El código postal lleva 5 dígitos.");
        String line = codes().get(zip);
        if (line == null) return new PostalCodeDto(zip, false, null, null, List.of());
        String[] p = line.split("\\|", -1);
        return new PostalCodeDto(zip, true, p[0], p[1], p[2].isEmpty() ? List.of() : List.of(p[2].split(";")));
    }

    private Map<String, String> codes() {
        Map<String, String> c = codes;
        if (c == null) {
            synchronized (this) {
                c = codes;
                if (c == null) codes = c = load();
            }
        }
        return c;
    }

    private static Map<String, String> load() {
        Map<String, String> m = new HashMap<>(48_000);
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                new GZIPInputStream(new ClassPathResource(FILE).getInputStream()), StandardCharsets.UTF_8))) {
            for (String l; (l = r.readLine()) != null; ) m.put(l.substring(0, 5), l.substring(6));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return m;
    }
}
