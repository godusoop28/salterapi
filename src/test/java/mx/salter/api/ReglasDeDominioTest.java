package mx.salter.api;

import static org.assertj.core.api.Assertions.assertThat;

import mx.salter.api.guide.GuideStatus;
import mx.salter.api.recipient.DuplicateDetector;
import mx.salter.api.recipient.DuplicateDetector.Candidate;
import mx.salter.api.recipient.DuplicateDetector.Level;
import mx.salter.api.common.AddressKeys;
import mx.salter.api.common.Text;
import org.junit.jupiter.api.Test;

class ReglasDeDominioTest {

    @Test
    void normalizaAcentosYMayusculas() {
        assertThat(Text.normalize("  JOSÉ   Pérez ")).isEqualTo("jose perez");
        assertThat(Text.digits("+52 (55) 1234-5678")).isEqualTo("5512345678");
    }

    @Test
    void duplicadosNoDependenSoloDelNombre() {
        Candidate a = Candidate.of("José", "Pérez", "55 1234 5678", "Reforma 1", "06000");
        assertThat(DuplicateDetector.compare(a, Candidate.of("jose", "perez", "5512345678", null, null))).isEqualTo(Level.EXACT);
        assertThat(DuplicateDetector.compare(a, Candidate.of("Jose", "Perez", null, "reforma 1", "06000"))).isEqualTo(Level.EXACT);
        assertThat(DuplicateDetector.compare(a, Candidate.of("José", "Pérez", "5500000000", "Otra", "01000"))).isEqualTo(Level.PROBABLE);
        assertThat(DuplicateDetector.compare(a, Candidate.of("Ana", "Ruiz", "5512345678", null, null))).isEqualTo(Level.PROBABLE);
        assertThat(DuplicateDetector.compare(a, Candidate.of("Ana", "Ruiz", null, null, null))).isEqualTo(Level.NONE);
    }

    @Test
    void maquinaDeEstadosImpideSaltos() {
        assertThat(GuideStatus.BORRADOR.canTransitionTo(GuideStatus.EN_TRANSITO)).isFalse();
        assertThat(GuideStatus.CONFIRMADA.canTransitionTo(GuideStatus.ENTREGADA)).isFalse();
        assertThat(GuideStatus.LISTA_SALIDA.canTransitionTo(GuideStatus.EN_TRANSITO)).isTrue();
        assertThat(GuideStatus.ENTREGADA.nextStatuses()).isEmpty();
        assertThat(GuideStatus.CANCELADA.nextStatuses()).isEmpty();
    }

    @Test
    void sucursalesPorDireccionNormalizada() {
        // Misma dirección escrita distinto: acentos, espacios, signos y abreviaturas
        assertThat(AddressKeys.of("Av. Juárez  No. 10, Col. Centro")).isEqualTo(AddressKeys.of("AVENIDA JUAREZ 10 COLONIA CENTRO"));
        // Direcciones distintas nunca comparten clave: número exterior, interior, colonia o C.P.
        assertThat(AddressKeys.of("Juárez 10")).isNotEqualTo(AddressKeys.of("Juárez 101"));
        assertThat(AddressKeys.of("Juárez 10 int 2")).isNotEqualTo(AddressKeys.of("Juárez 10 int 3"));
        assertThat(AddressKeys.of("Juárez 10, Centro, 62000")).isNotEqualTo(AddressKeys.of("Juárez 10, Norte, 62000"));
        assertThat(AddressKeys.of("Juárez 10, Centro, 62000")).isNotEqualTo(AddressKeys.of("Juárez 10, Centro, 62900"));
        // Parecidas pero no iguales: se avisa, no se unen
        assertThat(AddressKeys.ambiguous("Avenida Juarez 10 Centro Jojutla", "Juarez 10 Centro Jojutla")).isTrue();
        assertThat(AddressKeys.ambiguous("Avenida Juarez 10 Centro", "Calle Morelos 55 Norte")).isFalse();
    }

    @Test
    void mismoNombreYTelefonoConOtroDomicilioEsOtraSucursal() {
        Candidate a = Candidate.of("Refacciones", "Sur", "55 1234 5678", "Reforma 1", "06000");
        assertThat(DuplicateDetector.compare(a, Candidate.of("Refacciones", "Sur", "5512345678", "Morelos 99", "62900"))).isEqualTo(Level.PROBABLE);
    }
}
