# Pendientes del cliente (SALTER)

Decisiones de negocio **no confirmadas**. El sistema funciona con valores provisionales, configurables o
claramente señalados; ninguno debe considerarse acuerdo definitivo hasta validarlo con SALTER.

> Nota: el documento de la reunión (`Salter_Reunion_Contexto_Integral_IA.pdf`) no estaba disponible en el entorno
> de desarrollo. Los requisitos se tomaron del brief técnico. Conviene revisar esta lista contra la transcripción.

## Documentos que SALTER debe proporcionar

| Material | Para qué se necesita | Estado actual |
|---|---|---|
| Ejemplo real de **guía** | Formato del PDF, campos obligatorios, tamaño, copias, QR/código de barras | ✅ Recibido (`GUIA SALTER.xls`, 11/11/2026). Implementado en `GuidePdfService` con PDF417 |
| Ejemplo de **manifiesto** | Columnas, firmas, totales, tamaño | Plantilla PROVISIONAL (`ManifestPdfService`) |
| Formato del **CD** (documento de origen) | Saber si es sólo una referencia o un documento con estructura propia | Campo de texto `cd_reference` |
| **Excel de destinatarios** (200–300) | Ajustar sinónimos de columnas y validaciones | Importador genérico con correspondencia manual |
| Campos obligatorios por documento | Validaciones al confirmar | Configurable: `guide.requiredFields` = `rcptStreet,rcptCity` |
| Reglas definitivas de estados | Nombres y transiciones | Ver tabla de estados abajo |
| Relación **recepción en destino ↔ entrega final** | ¿Son dos eventos distintos? | Se tratan como distintos; configurable |
| Reglas de autorización | Quién confirma, quién autoriza salidas | Permisos configurables por rol y usuario |
| Evidencias obligatorias (foto, firma, GPS) | Bloquear o no la entrega | Opcionales; adjuntos disponibles |

## Decisiones provisionales y su impacto

| # | Tema | Valor provisional | Dónde se cambia | Impacto si cambia |
|---|---|---|---|---|
| 1 | Formato de folio | ✅ Según boceto: siglas del remitente + 9 dígitos (`ATM 000000001`), consecutivo por siglas, sin huecos | Remitente → "Siglas del folio"; `guide.folioDigits` | Confirmar si el consecutivo es por remitente (implementado) o global. |
| 2 | Momento del folio | Se asigna **al confirmar** (los borradores no consumen folio) | `GuideService.doConfirm` | Medio |
| 3 | Estados de guía | Borrador, Confirmada, Lista para salida, En tránsito, Recibida en destino, Entrega final confirmada, Con incidencia, Retenida, Cancelada | `GuideStatus` | Medio: migración de datos si cambian nombres |
| 4 | Recepción antes de entrega | Obligatoria (`delivery.requireReception=true`) | Configuración | Bajo: con `false` se permite En tránsito → Entregada |
| 5 | Estados de manifiesto | Borrador → Cerrado → Despachado; se puede reabrir si no salió | `Manifest.Status` | Medio |
| 6 | Cerrar ≠ autorizar ≠ despachar | Cerrar (Operaciones) → autorizar (Encargado) → registrar despacho (Operaciones). El mismo usuario ADMIN puede hacer los tres | `ManifestService` | Confirmar si el autorizador debe ser distinto de quien cerró |
| 7 | Manifiesto por remitente | Opcional (puede mezclar remitentes si no se indica) | `ManifestService.replaceGuides` | Bajo |
| 8 | Capturista: confirmar guías | **No** por defecto; se concede por rol o por usuario | Usuarios → permisos | Ninguno (configurable) |
| 9 | Capturista: importar | **No** por defecto; se concede por rol o por usuario | Usuarios → permisos | Ninguno (configurable) |
| 10 | Turnos | Matutino 06–14, Vespertino 14–22, Nocturno 22–06 | Catálogo de turnos | Bajo |
| 11 | Conceptos de mercancía | Caja, Sobre, Tarima, Bulto | Catálogo | Bajo |
| 12 | Duplicados de destinatarios | Exacto = mismo nombre + (teléfono o calle+CP); probable = mismo teléfono o mismo nombre | `DuplicateDetector` | Bajo |
| 13 | Diferencias en recepción | Abren incidencia automáticamente (tipo DIFERENCIA_RECEPCION) | `OperationService.receive` | Bajo |
| 14 | Incidencias permitidas | Sólo en tránsito o recibida en destino | `IncidentService` | Bajo |
| 15 | Correcciones | Sólo guías Confirmadas (antes de cerrar manifiesto), auditadas con antes/después | `GuideService.correct` | Medio |
| 16 | Datos del rastreo público | Folio, estado, eventos genéricos, ciudad/estado destino | `TrackingController` | Bajo |
| 17 | Asignación de repartidor | Opcional al despachar; también manual en cualquier estado no terminal | `AssignmentService` | Bajo |
| 18 | Código de barras | PDF417 versionado `FOLIO\|V2\|ORIGEN\|DESTINO\|PIEZAS\|PESO\|FECHA\|SUBRUTA\|SERVICIO\|COMPROMISO`, sin datos personales; leído en pruebas con zxing | `GuideBarcode` | Probar con el lector físico que usarán |
| 20 | Clave junto a piezas (`CVA-01`) | ✅ **Es la SUBRUTA** (confirmado). Columna propia `guides.sub_route` (V9); los valores que se habían copiado en `cd_reference` se movieron a `sub_route` | Formulario → "Subruta" | — |
| 21 | Fecha compromiso | Fecha de confirmación + días del servicio (`guide.services` = `ORDINARIO:1,EXPRESS:0`); editable al capturar | Configuración | Confirmar días por servicio y si se excluyen domingos |
| 22 | Plazas (PBA, OAX) | Texto de 2–5 letras; origen por defecto del remitente, destino obligatorio para confirmar | Remitente → "Plaza de origen" | Si hay catálogo oficial de plazas se puede convertir en lista |
| 19 | Almacenamiento de archivos | Cloudinary (recursos privados) si existe `CLOUDINARY_URL`; si no, PostgreSQL. Máx. 5 MB | `FileStorage` | Bajo |

## Decisiones de V9 (actualización integral)

| # | Tema | Valor implementado | Dónde se cambia | Por confirmar |
|---|---|---|---|---|
| 23 | Manifiesto en preparación por ruta | Uno por ruta de embarque; incluye guías de cualquier fecha mientras esté abierto | Índice `ux_manifests_open_route` | Si debe partirse por fecha o turno |
| 24 | Guías «No viaja» | No se despachan; al registrar la salida quedan en el historial del manifiesto y pasan al siguiente en preparación de su ruta | `ManifestService.dispatch` | — |
| 25 | Gráfica del día del cliente | Guías **confirmadas hoy** (hora de México), sin canceladas | `ReportService.today` | Si debe ser «guías con movimiento hoy» |
| 26 | Versión de la guía para cliente | **Sin nombre, contacto, calle ni firma del consignatario**: sólo el destino geográfico (municipio, estado y C.P.). Sustituye la decisión anterior (llevaba consignatario y firma). La interna conserva todo, para personal operativo | `GuidePdfService.Variant` | Qué versión se pega en el bulto |
| 27 | Formato del manifiesto | Plantilla PROVISIONAL mejorada (ruta, totales, viaja/no viaja, cambios de ruta, firmas) | `ManifestPdfService` | Ejemplo oficial del cliente |
| 28 | DPN | No existe en el código ni en el importador; el reporte de guías no exporta identificadores de bulto (LPN/DPN) | `ReportExporter` | Confirmar en qué documento aparece el DPN |
| 29 | Traslado entre locales / centros de reparto | Implementado con permiso `ROUTES_REASSIGN`, motivo e historial. El local es texto con sugerencias de los ya usados: no hay catálogo de centros | `GuideService.transfer` | Lista oficial de centros |
| 30 | Correspondencia manual de columnas del reporte de carga | El importador de guías detecta encabezados por sinónimos; si no los reconoce indica las columnas requeridas | `GuideImportService.findHeader` | Si llegarán reportes con otros encabezados |
| 31 | Cliente del reporte con el nombre escrito distinto al listado | Se relaciona solo ("PROBABLE") si comparte 2+ palabras del nombre y el mismo C.P. con UN único cliente del catálogo (ej. MARGARITO JIMENEZ AMAYA = JIMENEZ AMAYA MARGARITOREFACCIONARIA JIMENEZ) | `GuideImportService.probable` | — |
| 32 | Subruta de clientes nuevos del reporte de carga | Se sugiere la subruta que tienen TODOS los clientes del catálogo del mismo municipio y ruta (Jiutepec/74 → CVA-04). Si hay varias (Cuernavaca: CVA-01 y CVA-02) se deja vacía | `GuideImportService.subRouteByCity` | — |

## Decisiones de V11 (preparación de manifiestos)

| # | Tema | Valor implementado | Dónde se cambia | Por confirmar |
|---|---|---|---|---|
| 33 | Guardado al importar | Subir el Excel guarda un manifiesto en preparación por ruta (`PREP-000001`), sin folios. Cada cambio se guarda solo y con control de versión | `PreparationService` | — |
| 34 | Quién ve una preparación | Todos los usuarios del mismo remitente; el personal interno ve todas | `PreparationService.visible` | — |
| 35 | Asignación de folios | Al confirmar las guías (`GUIDES_CONFIRM`). Si quedan provisionales, cerrar el manifiesto también se los asigna | `ManifestService.close` | Si cerrar debe exigir `GUIDES_CONFIRM` |
| 36 | Sucursales | Mismo cliente con otra dirección = otra sucursal. Lo ambiguo se avisa y no se junta solo | `GuideImportService`, `AddressKeys` | — |
| 37 | Peso y dimensiones de guías importadas | NO APLICA (el reporte no los trae) | `GuideImportService.createGuide` | — |
| 38 | Cliente en guías agregadas a mano | Se busca en todo el catálogo del remitente. Dar de alta es una decisión aparte; antes de guardar se compara nombre (en cualquier orden) y domicilio. Una sucursal nueva hereda el número de cliente | `RecipientService`, `DuplicateDetector` | Si se necesita un campo «nombre comercial» aparte (hoy se busca por el nombre registrado) |
| 39 | Autollenado por C.P. | Municipio, estado y colonias de GeoNames (CC BY 4.0), incluidos en la aplicación. Es ayuda: puede faltar algún C.P. y todo es editable. El catálogo de Correos de México no se usa porque prohíbe redistribuirlo | `PostalCodeController`, `data/codigos-postales-mx.txt.gz` | — |
| 40 | Firmas del reporte («Chofer / Embarcador») | El pie de firmas se imprime en cualquier página: un renglón sólo abre cliente por su estructura (pedido numérico, domicilio o LPN) y los LPN que siguen son del cliente anterior. Las preparaciones abiertas afectadas se corrigen al arrancar y piden volver a subir el archivo | `ReportRows`, `GuideImportService.Reader`, `PreparationService.reconcile` | — |
