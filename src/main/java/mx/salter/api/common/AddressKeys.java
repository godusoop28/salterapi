package mx.salter.api.common;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Comparación de domicilios de entrega. Dos direcciones son LA MISMA sólo si coinciden tras normalizar acentos,
 * signos, espacios y abreviaturas ("Av. Uno No. 10" = "AVENIDA UNO, 10"). Lo que se parece pero no es igual se
 * reporta como ambiguo para que lo revise una persona; nunca se une automáticamente.
 */
public final class AddressKeys {
    private AddressKeys() {}

    private static final Map<String, String> ABBREVIATIONS = Map.ofEntries(
            Map.entry("av", "avenida"), Map.entry("ave", "avenida"), Map.entry("avda", "avenida"),
            Map.entry("blvd", "boulevard"), Map.entry("blv", "boulevard"), Map.entry("bulevar", "boulevard"), Map.entry("boulevar", "boulevard"),
            Map.entry("carr", "carretera"), Map.entry("carret", "carretera"), Map.entry("col", "colonia"),
            Map.entry("int", "interior"), Map.entry("mza", "mz"), Map.entry("manzana", "mz"), Map.entry("manza", "mz"),
            Map.entry("lote", "lt"), Map.entry("loc", "local"), Map.entry("prol", "prolongacion"), Map.entry("priv", "privada"),
            Map.entry("cda", "cerrada"), Map.entry("esq", "esquina"), Map.entry("fracc", "fraccionamiento"),
            Map.entry("gral", "general"), Map.entry("kilometro", "km"), Map.entry("fed", "federal"));
    /** "No. 10", "Num 10", "Ext 10" = "10". */
    private static final Set<String> NUMBER_WORDS = Set.of("no", "num", "numero", "nro", "ext", "exterior");

    private static List<String> tokens(String raw) {
        if (raw == null) return List.of();
        String s = Text.normalize(raw).replaceAll("[.@-]", " ").replaceAll("(\\d)([a-z])", "$1 $2")
                .replaceAll("\\s+", " ").trim().replaceAll("\\bs n\\b|\\bsin numero\\b", "sn");
        List<String> in = Arrays.stream(s.split(" ")).filter(t -> !t.isBlank()).toList();
        List<String> out = new ArrayList<>();
        for (int i = 0; i < in.size(); i++) {
            String t = in.get(i);
            boolean beforeNumber = i + 1 < in.size() && in.get(i + 1).matches("\\d+");
            if (NUMBER_WORDS.contains(t) && beforeNumber) continue;
            if (i == 0 && t.equals("c")) t = "calle";
            out.add(ABBREVIATIONS.getOrDefault(t, t));
        }
        return out;
    }

    /** Clave comparable de la dirección completa; vacía si no hay dirección. */
    public static String of(String raw) {
        return String.join(" ", tokens(raw));
    }

    private static Set<String> numbers(List<String> tokens) {
        Set<String> n = new HashSet<>();
        for (String t : tokens) if (t.matches("\\d+")) n.add(t);
        return n;
    }

    private static double similarity(List<String> a, List<String> b) {
        Set<String> all = new HashSet<>(a);
        all.addAll(b);
        if (all.isEmpty()) return 0;
        Set<String> common = new HashSet<>(a);
        common.retainAll(new HashSet<>(b));
        return (double) common.size() / all.size();
    }

    /** Escritas distinto pero con los mismos números y casi las mismas palabras: podría ser el mismo domicilio. */
    public static boolean ambiguous(String a, String b) {
        List<String> x = tokens(a), y = tokens(b);
        if (x.isEmpty() || y.isEmpty() || x.equals(y)) return false;
        Set<String> nx = numbers(x), ny = numbers(y);
        double s = similarity(x, y);
        if (nx.equals(ny)) return s >= 0.5;
        return (nx.containsAll(ny) || ny.containsAll(nx)) && s >= 0.7;
    }

    /** Calles claramente distintas (otra calle, o la misma con otro número). Con alguna vacía no se puede afirmar. */
    public static boolean differentStreet(String a, String b) {
        List<String> x = tokens(a), y = tokens(b);
        if (x.isEmpty() || y.isEmpty()) return false;
        Set<String> nx = numbers(x), ny = numbers(y);
        double s = similarity(x, y);
        if (s < 0.2) return true;
        boolean otherNumber = !nx.isEmpty() && !ny.isEmpty() && nx.stream().noneMatch(ny::contains);
        return otherNumber && s < 0.8;
    }
}
