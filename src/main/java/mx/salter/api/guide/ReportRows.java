package mx.salter.api.guide;

import java.util.Set;
import java.util.regex.Pattern;
import mx.salter.api.common.Text;

/**
 * Qué es cada texto de un reporte de carga: rótulo operativo (chofer, embarcador, firma, totales…), línea para firmar,
 * encabezado o número de pedido. Un rótulo es una celda formada SÓLO por palabras operativas: «Refaccionaria El
 * Chofer» no lo es.
 */
public final class ReportRows {
    private ReportRows() {}

    private static final Set<String> LABELS = Set.of("chofer", "choferes", "operador", "conductor", "transportista", "embarcador",
            "embarque", "responsable", "encargado", "firma", "firmas", "firmo", "recibi", "recibido", "recibio", "recibe", "entrega",
            "entrego", "entregado", "sello", "fecha", "hora", "observacion", "observaciones", "nota", "notas", "comentarios", "total",
            "totales", "subtotal", "subtotales", "bultos", "piezas", "pagina", "hoja", "placas", "licencia", "unidad", "elaboro", "reviso",
            "autorizo", "conformidad", "nombre");
    /** Acompañan a un rótulo, pero por sí solas no lo son. */
    private static final Set<String> FILLERS = Set.of("de", "del", "la", "el", "los", "las", "y", "e", "o", "en", "por", "quien", "a",
            "nombres", "completo", "general", "guias", "pedidos", "clientes", "cliente");
    /** «Chofer: Juan Pérez»: rótulo con su dato en la misma celda. */
    private static final Pattern PREFIXED = Pattern.compile("^([^:]{3,40}):.*$", Pattern.DOTALL);
    private static final Pattern RULE_LINE = Pattern.compile("^[_\\-.=*\\s]{3,}$");
    private static final Pattern ATM_ORDER = Pattern.compile("^\\d{4,12}([\\s,;/]+\\d{4,12})*$");
    private static final Set<String> NAME_HEADERS = Set.of("nombre de cliente", "cliente", "nombre del cliente");
    private static final Set<String> ORDER_HEADERS = Set.of("pedido", "pedidos", "no pedido", "no. pedido", "numero de pedido");

    static boolean isNameHeader(String cell) {
        return NAME_HEADERS.contains(Text.normalize(cell));
    }

    static boolean isOrderHeader(String cell) {
        return ORDER_HEADERS.contains(Text.normalize(cell));
    }

    /** Celda que sólo rotula: palabras operativas (con números, como «Total 59») o una línea para firmar. */
    public static boolean isLabel(String cell) {
        if (cell == null || cell.isBlank()) return false;
        String raw = cell.trim();
        if (RULE_LINE.matcher(raw).matches()) return true;
        var prefixed = PREFIXED.matcher(raw);
        if (prefixed.matches() && onlyLabels(prefixed.group(1))) return true;
        return onlyLabels(raw);
    }

    private static boolean onlyLabels(String text) {
        boolean label = false;
        for (String w : Text.normalize(text).replaceAll("[.\\-@]", " ").trim().split("\\s+")) {
            if (LABELS.contains(w)) label = true;
            else if (!FILLERS.contains(w) && !w.matches("\\d*")) return false;
        }
        return label;
    }

    /**
     * Número de pedido admisible. En el reporte de Auto Todo ({@code atm}) son sólo dígitos; en otros formatos puede ser
     * cualquier código que no sea un rótulo.
     */
    public static boolean isOrder(String order, boolean atm) {
        if (order == null || order.isBlank()) return false;
        return atm ? ATM_ORDER.matcher(order.trim()).matches() : !isLabel(order);
    }

    /** Renglón cuyo «cliente» es un rótulo y cuyo «pedido» falta o es otro rótulo: nunca es un destinatario. */
    public static boolean isOperational(String client, String orders) {
        return isLabel(client) && (orders == null || orders.isBlank() || isLabel(orders));
    }
}
