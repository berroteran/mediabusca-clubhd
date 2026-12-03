# Revisión de fuentes y controles de esta ampliación

Fecha: 2026-11-23. Alcance: importador local de créditos/premios TMDB y Wikidata, SQLite y exportación auditable. Responsable técnico: mantenedor del catálogo. No es una certificación legal ni una auditoría de la aplicación completa.

## Aplicabilidad y flujo observado

El proyecto es un catálogo Java/SQLite local. El código nuevo envía identificadores de películas a TMDB y consultas de identificadores/relaciones cinematográficas a Wikidata; recibe créditos y premios y los guarda localmente con procedencia. La credencial TMDB se envía solamente como encabezado. No se añaden cobros, cuentas, marketing, cookies, IA, imágenes binarias ni publicación externa.

La jurisdicción y el uso comercial no están establecidos por el código: REVIEW para cualquier distribución comercial o publicación. La autorización del usuario cubre implementación, piloto en copia y carga local condicionada al éxito; no equivale a una licencia comercial de proveedor.

## Evidencias y checklist de alcance

| Controles de la skill | Estado | Evidencia / límite / acción |
|---|---|---|
| LEG-01..05, LEG-07..08 | N/A en este cambio | No hay altas de usuarios, formularios o textos legales nuevos. No se evalúan las obligaciones de una publicación completa. |
| LEG-06 | PASS técnico / REVIEW de publicación | Proveedores y finalidad documentados en README; no se publica un nuevo aviso legal definitivo. |
| DAT-01..02 | PASS técnico | Inventario anterior; WikidataSource.RETAINED limita las propiedades almacenadas. Solo nombres públicos, identificadores y participaciones/premios relevantes. No biografías generales. |
| DAT-03 | REVIEW | Caché HTTP reutilizable durante 24 h; evidencias y backups locales se conservan para auditoría. No se ha fijado una obligación jurídica de retención ni un borrado automático. |
| DAT-04..06 | N/A en este cambio / REVIEW de servicio | Consultas SQL y exportación disponibles; no existe un nuevo portal de interesados o contrato de servicio público. |
| DAT-07..08 | N/A | No se introduce marketing, segmentación ni registro de menores. |
| DAT-09 | REVIEW | Solicitudes salientes a servicios públicos; no se declara una jurisdicción ni una base legal inventada. |
| DAT-10 | N/A | El importador no envía los datos a un servicio de IA. |
| TRK-01..05 | N/A | Importador CLI sin navegador, cookies, SDKs o analítica nuevos. |
| A11Y-01..06 | N/A en este cambio | No se crean pantallas; se verifica compatibilidad con el exportador existente sin certificar su accesibilidad. |
| MKT-01..08 | N/A | Sin marketing, testimonios o mecanismos de venta nuevos. |
| PAY-01..05 | N/A | Sin cobros, suscripciones o promesas de SLA. |
| IP-01..02 | PASS de inventario / REVIEW de distribución | pom.xml declara las mismas versiones de SQLite/Jackson del proyecto. No se añade proveedor comercial ni se afirma una auditoría exhaustiva de dependencias. |
| IP-03, IP-05..06 | PASS de documentación / REVIEW de publicación | Fuente por dato, URLs, fechas, revisiones y referencias recuperables. Condiciones oficiales enlazadas abajo. Atribución y licencia deben mantenerse al consumir/exportar datos. |
| IP-04 | N/A para nuevos binarios | No se descargan imágenes, vídeo o fuentes. Los datos recibidos siguen sujetos a las condiciones de proveedor. |
| SEC-01 | PASS | No se afirman certificaciones ni cumplimiento jurídico automático. |
| SEC-02 | PASS de transporte / REVIEW local | Endpoints externos HTTPS; la protección física/permisos/cifrado del disco local no se certifican. |
| SEC-03 | PASS de alcance | Token por archivo/entorno, no por URL ni parámetro de valor visible; no se altera autorización de otros sistemas. |
| SEC-04 | PASS técnico | Errores normalizados, sin cuerpos arbitrarios ni encabezados; procedencia por registro, hash y versión. |
| SEC-05 | PASS de secreto / REVIEW dependencias | No se versionan secretos; no se afirma escaneo completo de vulnerabilidades. |
| SEC-06 | N/A en este cambio | No se crea una operación de servicio ni se prometen plazos de incidentes. |
| SEC-07 | PASS técnico | 12 pruebas del módulo y 16 del clasificador/exportador, piloto de 25 películas con idempotencia, verificación total SQLite/evidencias y auditoría de 26 tablas originales correctas; revisión independiente apta para entrega. Evidencia: ../data/enrichment-20261122/RUN_REPORT.md. |

## Condiciones consultadas

- [TMDB FAQ](https://developer.themoviedb.org/docs/faq): uso no comercial gratuito con atribución, logotipo/aviso requeridos; uso comercial sujeto a licencia. La obtención de una credencial no demuestra autorización para cualquier redistribución.
- [TMDB créditos](https://developer.themoviedb.org/reference/movie-credits): acceso al reparto/equipo por película autenticado.
- [Wikidata acceso](https://www.wikidata.org/wiki/Wikidata:Data_access): datos estructurados CC0; identificación del cliente, consultas acotadas y respeto de límites y Retry-After.
- [Wikidata premios](https://www.wikidata.org/wiki/Wikidata:WikiProject_Award/en): conservar declaraciones y calificadores para evitar atribuciones erróneas.

No se identificó en este alcance un impedimento técnico para la importación local autorizada. Los puntos REVIEW no se presentan como resueltos y requieren reevaluación si cambia la finalidad, se comercializa o se publica contenido. No se publicaron textos legales ni nuevos activos.
