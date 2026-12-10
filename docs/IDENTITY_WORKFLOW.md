# Identificación con trabajo separado del catálogo

El inventario de entrada es `links`. Se consultan `extracted_title`,
`release_year`, URL, flags y `movie_id`; los IDs IMDb/TMDB pertenecen a `movie`.
La ausencia de IMDb significa trabajo pendiente, no inexistencia en IMDb.

El proceso utiliza Java 21 y las dependencias existentes. V1 y V2 siguen siendo
lectoras. No se añaden tablas, columnas, capturas ni logs al catálogo.

## Dos archivos con responsabilidades distintas

- `data/Club-HD 2026.sqlite`: proyección de 21 tablas para V1 y V2. Solo
  contiene las identidades y los metadatos seleccionados para la interfaz.
- `private/identity-work/identity-work.sqlite`: catálogo de mantenimiento,
  cola reanudable, candidatos, respuestas e historial privado. Está ignorada
  por Git. Véase [mantenimiento y publicación](CATALOG_WORK.md).

La búsqueda lee las tablas operativas en modo de solo lectura. El lanzador
usa la base intermedia para las operaciones de mantenimiento y registra allí la
cola y las decisiones. La proyección del navegador no admite este flujo.
Los respaldos y las compilaciones se realizan fuera del repositorio.

## Flujo

1. Crear trabajos desde enlaces sin `movie_id`, películas sin IMDb y conflictos
   conocidos seleccionados explícitamente, incluso si dicen `MATCHED`.
2. Conservar los títulos y años publicados. Cada enlace huérfano mantiene su
   propio trabajo; compartir título/año permite reutilizar consultas, no fusionar
   identidades. Las variantes ya asociadas a una película comparten su trabajo.
3. Con `--scan-posts true`, abrir las URLs del alcance y leer exclusivamente la
   publicación inicial del hilo de Club-HD. Se extraen IDs IMDb/TMDB, aliases,
   años, director, duración y sinopsis. Las respuestas HTML y los datos extraídos
   se guardan en `attempt`, en la auxiliar. No se leen IDs de respuestas, citas,
   firmas ni navegación. Un fallo de acceso o de extracción queda registrado;
   nunca se interpreta como ausencia de la película en un proveedor.
4. Consultar el índice oficial IMDb disponible y TMDB. Los IDs existentes o
   descubiertos son candidatos; un ID incorrecto no bloquea buscar por título.
   Se contrastan nombres y aliases documentados, años de estreno, tipo y
   unicidad. Un resultado IMDb sin TMDB puede quedar identificado solo en IMDb.
   Las fechas regionales sirven para revisar discrepancias; por sí solas no
   autorizan a asociar automáticamente un homónimo de otro año. Los IDs ya
   rechazados por la revisión de fuentes se conservan como evidencia negativa.
   Un ID publicado tampoco acredita identidad por sí solo: se comprueba su
   correspondencia única con el proveedor, tipo, año y contexto del post. Puede
   desambiguar títulos traducidos con director y duración compatibles. Si
   contradice el contexto, hay varios IDs o la asociación anterior ya fue
   rechazada, el resultado requiere revisión explícita.
5. Si hay dudas, mostrar los candidatos y generar consultas de descubrimiento
   web. Los IDs obtenidos por buscador o IA son hipótesis y vuelven al proveedor
   para verificarse. La búsqueda web queda asistida, no depende de automatizar
   una página pública de Google, DuckDuckGo o un chat con cuenta/coste no definidos.
6. Continuar con el siguiente trabajo ante ausencia de coincidencias o error
   recuperable. Los estados y sus motivos se conservan solo en la auxiliar.
   Los conflictos y las nominaciones/rechazos conocidos se conservan entre
   ejecuciones; no es necesario repetir sus archivos de entrada para reanudar.
   La caché de respuestas HTTP correctas dura 24 horas.
7. Aplicar confirmados tras el ensayo sobre una copia. Se comprueban los datos
   fuente de nuevo dentro de una transacción. Se reutiliza una película existente
   por identidad compatible o se crea una nueva únicamente para una identidad
   confirmada. Nunca se fusiona por nombre/año solamente.

Los packs quedan fuera de la identificación individual. Cortos y documentales
individuales siguen siendo válidos. Los enlaces `744` y `6403` de Batman y
Superman permanecen diferidos por defecto. `--include-deferred true` permite
revisarlos expresamente sin cambiar su flag ni clasificarlos como packs. No se
eliminan pendientes anteriores del catálogo.

## Comandos

Desde la raíz del proyecto:

```powershell
.\Actualizar-Datos.bat resolve-identities --work-db private\identity-work\identity-work.sqlite --token-file private\TMDB-token.txt --imdb-index <indice-local.db>
.\Actualizar-Datos.bat identity-report --work-db private\identity-work\identity-work.sqlite
.\Actualizar-Datos.bat select-identity --work-db private\identity-work\identity-work.sqlite --key movie:123 --tmdb-id 456 --basis "Motivo y fuente de la revisión"
.\Actualizar-Datos.bat apply-identities --work-db private\identity-work\identity-work.sqlite
```

El informe `private/identity-work/identity-review.html` se abre directamente en
el navegador. Muestra publicaciones de origen, candidatos y sus fichas, estados,
sinopsis y consultas web. La selección explícita se hace mediante el comando
anterior; la página no guarda cambios en SQLite.

Opciones de búsqueda: `--limit N`, `--conflict-ids 123,456`, `--pending-file
<auditoria.json>`, `--hints <nominaciones.json>`, `--retry-review true` y
`--recheck-all true`. `--post-scope <manifiesto.json>` limita la resolución y la
lectura de páginas a las claves `works[].workKeys`, conserva como evidencia
negativa `confirmedBadPairs` e incluye los montajes expresamente marcados
`includeCommercialMontage`. `--scan-posts true` descarga sus publicaciones con
cuatro lectores; sin esa opción se reutiliza la evidencia ya conservada. La
base auxiliar puede contener otros trabajos: sus totales de estados no son un
conteo de películas únicas del manifiesto.

Un índice selectivo IMDb no cubre toda IMDb: una ausencia
en ese índice nunca acredita que la obra no exista. `--import-work <auxiliar>`
reutiliza resultados en un ensayo únicamente cuando títulos, años, enlaces e
IDs previos coinciden; la huella se conserva ligada al catálogo de destino.

Formato de nominaciones:

```json
{"movie:123": [{"imdbId": "tt1234567", "origin": "URL o referencia", "sourceUrls": ["URL original del enlace"]}]}
```

`enrich` y `retry-unresolved` ahora utilizan este flujo auxiliar. Buscar,
seleccionar y emitir el informe no ejecuta la preparación/exportación del
catálogo. `apply-identities` sí prepara la exportación después de la carga.

## Aplicación y límites

Solo se aplican `CONFIRMED` e `IMDB_ONLY`, con un único candidato confirmado.
`REVIEW`, `NO_MATCH`, `ERROR` y `PENDING` nunca producen filas de fallo nuevas
en el catálogo. La confirmación en un proveedor puede bastar; no se conserva un
par IMDb/TMDB contradictorio para rellenar campos.
Las asociaciones previamente demostradas incorrectas requieren una selección
explícita. Las nuevas identidades disponibles solo en TMDB también se ofrecen
para selección, sin inventarles un IMDb.

### Ediciones comerciales continuas de obras televisivas

Una obra identificada como miniserie en IMDb puede tener una edición comercial
continua. No se exige inventar otra ficha de película para identificar ese
archivo. La excepción revisada se limita a las cuatro entradas de
`tools/java/catalog-classifier/src/main/resources/continuous-editions.json`: los dos Halo,
Pokémon: The Arceus Chronicles y Aquaman: King of Atlantis.

Se conserva el tipo real de IMDb y se verifica la relación entre la obra y la
edición con fuentes del editor o distribuidor, duración de la edición, URL
original, créditos e identificadores. La resolución del vídeo no identifica
la obra. El registro del catálogo recibe el IMDb global y mantiene
`movie.tmdb_id` nulo: un ID del espacio `/tv/` no puede utilizarse como ID de
`/movie/`.

El raw televisivo queda intacto en la auxiliar. Una proyección separada contiene
únicamente los campos corroborados para la misma obra y edición. Se vuelve a
validar dentro de la transacción; la huella y la publicación deben coincidir.
No se copian puntuaciones de serie como puntuaciones de película ni minutos de
episodio como duración del montaje. Personas o créditos contradictorios quedan
fuera, y los desconocidos no se inventan. Esta excepción no habilita cargas
generales de series ni elimina la revisión de discrepancias de otras obras.

Una corrección de identidad requiere reemplazar los metadatos vinculados con
datos de la nueva identidad. Si existen premios, categorías, colecciones,
ratings o referencias de biblioteca que no se puedan reconciliar con seguridad,
se deja el caso en revisión en la auxiliar. El resto del lote continúa.
Los títulos y años originales, enlaces, ediciones, calidades, flags y datos
personales se preservan. No se restauran los módulos/tablas de auditoría retirados.
