-- =====================================================================
-- SALTER · V11: preparaciones de manifiesto (borradores persistentes de la importación de Excel),
--               traslados entre locales, varios pedidos por guía y permisos de Operaciones.
-- Migración incremental: no modifica V1–V10 ni elimina datos.
-- =====================================================================

-- ─────────────── 1. Preparación de manifiesto ───────────────
-- Lo que se importó de un Excel (más las guías agregadas a mano) ANTES de generar las guías. No consume folios.
-- Una por ruta de embarque; todas las de un mismo archivo comparten el lote (batch_id).
CREATE TABLE manifest_preparations (
    id                  BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    batch_id            BIGINT      NOT NULL REFERENCES guide_import_batches (id),
    sender_id           BIGINT      NOT NULL REFERENCES senders (id),
    shipping_route_id   BIGINT REFERENCES shipping_routes (id),
    route_change_reason VARCHAR(700),
    status              VARCHAR(20) NOT NULL DEFAULT 'EN_PREPARACION'
                        CHECK (status IN ('EN_PREPARACION', 'CONFIRMADA', 'CANCELADA')),
    file_route          VARCHAR(20),
    notes               VARCHAR(1000),
    default_destination VARCHAR(5),
    service_type        VARCHAR(30),
    keep_lpn            BOOLEAN     NOT NULL DEFAULT TRUE,
    notes_from_file     BOOLEAN     NOT NULL DEFAULT TRUE,
    ignored_rows        JSONB,
    manifest_id         BIGINT REFERENCES manifests (id) ON DELETE SET NULL,
    cancel_reason       VARCHAR(500),
    created_by          BIGINT      NOT NULL REFERENCES users (id),
    updated_by          BIGINT REFERENCES users (id),
    confirmed_by        BIGINT REFERENCES users (id),
    confirmed_at        TIMESTAMPTZ,
    -- Se incrementa en cada guardado: impide sobrescribir en silencio lo que cambió otro operador.
    version             BIGINT      NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);
-- Volver a subir el mismo archivo continúa la preparación abierta: nunca hay dos abiertas del mismo lote y ruta.
CREATE UNIQUE INDEX ux_preparations_open ON manifest_preparations (batch_id, coalesce(shipping_route_id, 0))
    WHERE status = 'EN_PREPARACION';
CREATE INDEX ix_preparations_sender ON manifest_preparations (sender_id, status, updated_at DESC);

-- Guías propuestas (provisionales) de la preparación.
CREATE TABLE manifest_preparation_rows (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    preparation_id BIGINT      NOT NULL REFERENCES manifest_preparations (id) ON DELETE CASCADE,
    request_id     UUID        NOT NULL,
    position       INTEGER     NOT NULL,
    source         VARCHAR(10) NOT NULL CHECK (source IN ('EXCEL', 'MANUAL')),
    included       BOOLEAN     NOT NULL DEFAULT TRUE,
    recipient_id   BIGINT REFERENCES recipients (id),
    data           JSONB       NOT NULL,
    origin         JSONB,
    guide_id       BIGINT REFERENCES guides (id),
    CONSTRAINT ux_preparation_rows_request UNIQUE (preparation_id, request_id)
);
CREATE INDEX ix_preparation_rows_order ON manifest_preparation_rows (preparation_id, position);

-- ─────────────── 2. Varios pedidos por guía ───────────────
-- Con 80 caracteres sólo cabían unos 8 pedidos por cliente y el resto se cortaba.
ALTER TABLE guides ALTER COLUMN order_reference TYPE VARCHAR(500);

-- ─────────────── 3. Traslado entre locales o centros ───────────────
ALTER TABLE guides ADD COLUMN current_location VARCHAR(160);

-- ─────────────── 4. Operaciones prepara manifiestos e incorpora guías provisionales ───────────────
-- Elabora borradores; NO confirma guías (GUIDES_CONFIRM) ni corrige las confirmadas.
INSERT INTO role_permissions (role_id, permission)
SELECT r.id, 'GUIDES_CREATE' FROM roles r WHERE r.code = 'OPERACIONES'
ON CONFLICT DO NOTHING;
