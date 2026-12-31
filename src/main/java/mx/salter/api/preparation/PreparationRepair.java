package mx.salter.api.preparation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** Al arrancar corrige las preparaciones abiertas que guardaron rótulos del reporte como clientes. Un fallo no impide arrancar. */
@Component
class PreparationRepair {
    private static final Logger log = LoggerFactory.getLogger(PreparationRepair.class);
    private final PreparationService preparations;

    PreparationRepair(PreparationService preparations) {
        this.preparations = preparations;
    }

    @EventListener(ApplicationReadyEvent.class)
    void onReady() {
        try {
            int fixed = preparations.repairMisread();
            if (fixed > 0) log.info("Preparaciones: {} renglón(es) operativos retirados", fixed);
        } catch (RuntimeException e) {
            log.error("No se pudieron corregir las preparaciones con rótulos guardados como clientes", e);
        }
    }
}
