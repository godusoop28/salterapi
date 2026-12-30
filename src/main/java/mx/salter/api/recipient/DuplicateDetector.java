package mx.salter.api.recipient;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import mx.salter.api.common.AddressKeys;
import mx.salter.api.common.Text;

/**
 * Reglas de duplicados (no dependen sólo del nombre):
 * <ul>
 *   <li>EXACTO: mismo nombre normalizado y (misma calle + código postal, o mismo teléfono sin domicilios distintos).
 *       Misma razón social y teléfono con OTRO domicilio es otra sucursal, no un duplicado.</li>
 *   <li>PROBABLE: mismo teléfono con otro nombre, o mismo nombre sin teléfono/dirección coincidentes.</li>
 * </ul>
 * El nombre se compara por sus palabras en cualquier orden y la calle con {@link AddressKeys}: la misma regla con la que
 * la importación de Excel separa sucursales.
 * Las reglas son PROVISIONALES y se documentan en PENDIENTES_CLIENTE.md.
 */
public final class DuplicateDetector {
    private DuplicateDetector() {}

    public enum Level { NONE, PROBABLE, EXACT }

    public record Candidate(String nameKey, String phoneDigits, String streetKey, String zip) {
        public static Candidate of(String first, String last, String phone, String street, String zip) {
            return new Candidate(wordsKey(Recipient.nameKey(first, last)), Text.digits(phone), AddressKeys.of(street), Text.trimToNull(zip));
        }

        public static Candidate of(Recipient r) {
            return new Candidate(wordsKey(r.getNameKey()), r.getPhoneDigits(),
                    AddressKeys.of(r.getAddress() == null ? null : r.getAddress().getStreet()),
                    r.getAddress() == null ? null : r.getAddress().getZip());
        }
    }

    /** {@code sameName}: es el mismo cliente. {@code similarAddress}: calle escrita distinto que podría ser la misma. */
    public record Match(Long recipientId, String name, Level level, String reason, String address, boolean sameName, boolean similarAddress) {
        public Match(Long recipientId, String name, Level level, String reason) {
            this(recipientId, name, level, reason, null, false, false);
        }
    }

    /** "FLORES ARAUJO, CLARA" = "CLARA FLORES ARAUJO". */
    static String wordsKey(String nameKey) {
        return Arrays.stream(nameKey.split("[ .-]+")).filter(w -> !w.isBlank()).sorted().collect(java.util.stream.Collectors.joining(" "));
    }

    public static Level compare(Candidate a, Candidate b) {
        boolean sameName = !a.nameKey().isEmpty() && a.nameKey().equals(b.nameKey());
        boolean samePhone = a.phoneDigits() != null && a.phoneDigits().equals(b.phoneDigits());
        boolean sameAddress = !a.streetKey().isEmpty() && a.streetKey().equals(b.streetKey())
                && Objects.equals(a.zip(), b.zip());
        boolean otherAddress = !a.streetKey().isEmpty() && !b.streetKey().isEmpty() && !sameAddress;
        if (sameName && (sameAddress || (samePhone && !otherAddress))) return Level.EXACT;
        if (samePhone || sameName) return Level.PROBABLE;
        return Level.NONE;
    }

    public static String reason(Candidate a, Candidate b) {
        List<String> r = new ArrayList<>();
        if (!a.nameKey().isEmpty() && a.nameKey().equals(b.nameKey())) r.add("mismo nombre");
        if (a.phoneDigits() != null && a.phoneDigits().equals(b.phoneDigits())) r.add("mismo teléfono");
        if (!a.streetKey().isEmpty() && a.streetKey().equals(b.streetKey()) && Objects.equals(a.zip(), b.zip())) r.add("misma dirección");
        return String.join(", ", r);
    }

    private static String addressText(Recipient r) {
        var a = r.getAddress();
        return a == null ? null : java.util.stream.Stream.of(a.getStreet(), a.getNeighborhood(), a.getCity(), a.getState(), a.getZip())
                .filter(x -> x != null && !x.isBlank()).collect(java.util.stream.Collectors.joining(", "));
    }

    public static List<Match> matches(Candidate c, List<Recipient> existing) {
        List<Match> out = new ArrayList<>();
        for (Recipient r : existing) {
            Candidate other = Candidate.of(r);
            Level l = compare(c, other);
            if (l != Level.NONE) out.add(new Match(r.getId(), r.fullName(), l, reason(c, other), addressText(r),
                    !c.nameKey().isEmpty() && c.nameKey().equals(other.nameKey()), l != Level.EXACT && !c.streetKey().isEmpty()
                    && (c.streetKey().equals(other.streetKey()) || AddressKeys.ambiguous(c.streetKey(), other.streetKey()))));
        }
        out.sort((x, y) -> y.level().compareTo(x.level()));
        return out;
    }
}
