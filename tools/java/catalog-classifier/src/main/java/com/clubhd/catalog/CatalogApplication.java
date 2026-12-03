package com.clubhd.catalog;

import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;
import com.clubhd.catalog.infrastructure.CompactCatalogRepository;
import com.clubhd.catalog.service.*;

import java.nio.file.Path;
import java.nio.file.Files;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

public final class CatalogApplication {
    public static void main(String[] args) throws Exception {
        if (args.length == 0) { usage(); return; }
        String command = args[0]; Map<String, String> options = options(args);
        Path database = Path.of(options.getOrDefault("db", "data/Club HD 2026.sqlite"));
        if (!database.getFileName().toString().equals("Club HD 2026.sqlite"))
            throw new IllegalArgumentException("La única base operativa es Club HD 2026.sqlite");
        if (java.util.Set.of("migrate-links", "normalize-title-variants", "refresh-titles", "classify", "reset-classifications",
                "restore-summit-directors", "export-html", "export-static", "refresh-source-link-metadata").contains(command))
            throw new IllegalArgumentException("Comando retirado: depende de datos que no forman parte del catálogo compacto.");
        if (options.containsKey("since")) throw new IllegalArgumentException("El catálogo compacto no conserva historial de cambios; omite --since.");
        try (SqliteCatalogRepository repository = new CompactCatalogRepository(database)) {
            switch (command) {
                case "import-original-links" -> {
                    Path source = Path.of(required(options, "source"));
                    var entries = MovieSourceLinks.read(source);
                    int retained = 0;
                    for (var entry : entries) if (entry.accepted()) {
                        repository.retainOriginalLink(entry.url(), entry.title(), source, entry.ordinal());
                        retained++;
                    }
                    repository.commit();
                    if (options.containsKey("report")) new com.fasterxml.jackson.databind.ObjectMapper()
                            .writerWithDefaultPrettyPrinter().writeValue(Path.of(options.get("report")).toFile(), entries);
                    System.out.printf("Originales de películas: %d aceptados; %d descartados.%n", retained, entries.size()-retained);
                }
                case "migrate-links" -> {
                    repository.commit();
                    System.out.println("Esquema links inicializado; inventario y relaciones separados.");
                }
                case "import" -> {
                    var result = new HtmlCatalogImporter().importFile(Path.of(required(options, "source")), repository);
                    System.out.printf("Importadas %d de %d URLs; omitidas %d sin año identificable.%n", result.importedLinks(), result.sourceLinks(), result.skippedLinks());
                    if (options.containsKey("curated")) {
                        var curated = new CuratedCategoryImporter().importFile(Path.of(options.get("curated")), repository);
                        System.out.printf("Curaduría: %d asignaciones; %d sin coincidencia.%n", curated.imported(), curated.unresolved());
                    }
                    repository.commit();
                }
                case "import-curated" -> {
                    var curated = new CuratedCategoryImporter().importFile(Path.of(required(options, "curated")), repository);
                    repository.commit();
                    System.out.printf("Curaduría: %d asignaciones; %d sin coincidencia.%n", curated.imported(), curated.unresolved());
                }
                case "classify" -> {
                    System.out.printf("Asignaciones automáticas: %d%n", new RuleClassifier().classify(repository));
                    repository.commit();
                }
                case "reset-classifications" -> {
                    int removedManual = repository.deleteNonRuleAssignments();
                    int removedRules = repository.deleteRuleAssignments();
                    int generated = new RuleClassifier().classify(repository);
                    int removedCategories = repository.deleteEmptyCategories();
                    repository.commit();
                    System.out.printf("Clasificaciones restauradas: %d manuales eliminadas, %d reglas anteriores recalculadas, %d asignaciones generadas, %d categorías vacías eliminadas.%n",
                            removedManual, removedRules, generated, removedCategories);
                }
                case "restore-summit-directors" -> {
                    var result = repository.restoreCuratedCategoryFromBackup(Path.of(required(options, "backup")), "OBRAS_CUMBRE_DE_SUS_DIRECTORES");
                    repository.commit();
                    System.out.printf("%s restaurada: %d de %d obras desde el respaldo.%n",
                            result.displayName(), result.restoredAssignments(), result.expectedAssignments());
                }
                case "enrich" -> {
                    int limit = Integer.parseInt(options.getOrDefault("limit", "100"));
                    var result = new TmdbEnrichmentService().enrich(repository, System.getenv("TMDB_API_TOKEN"), limit);
                    repository.commit();
                    System.out.printf("TMDb: %d coincidencias, %d ambiguas, %d no encontradas.%n", result.matched(), result.ambiguous(), result.notFound());
                }
                case "retry-unresolved" -> {
                    int limit = Integer.parseInt(options.getOrDefault("limit", "100"));
                    var result = new TmdbEnrichmentService().retryUnresolved(repository, System.getenv("TMDB_API_TOKEN"), limit);
                    repository.commit();
                    System.out.printf("TMDb reintento: %d coincidencias, %d ambiguas, %d no encontradas.%n", result.matched(), result.ambiguous(), result.notFound());
                }
                case "load-imdb-ratings" -> {
                    var result = new ImdbRatingsImporter().importFile(Path.of(required(options, "ratings")), repository);
                    repository.commit();
                    System.out.printf("IMDb: %d filas analizadas, %d películas con ID, %d ratings importados (%s).%n",
                            result.scannedRows(), result.candidateMovies(), result.importedRatings(), result.snapshotDate());
                }
                case "refresh-collections" -> {
                    TmdbEnrichmentService service = new TmdbEnrichmentService();
                    int updated = options.containsKey("since")
                            ? service.refreshCollectionsUpdatedSince(repository, System.getenv("TMDB_API_TOKEN"), Instant.parse(options.get("since")))
                            : service.refreshCollections(repository, System.getenv("TMDB_API_TOKEN"));
                    repository.commit();
                    System.out.printf("Colecciones TMDb actualizadas: %d películas.%n", updated);
                }
                case "refresh-collection-members" -> {
                    int updated = new TmdbEnrichmentService().refreshCollectionMembers(repository, System.getenv("TMDB_API_TOKEN"));
                    repository.commit();
                    System.out.printf("Colecciones TMDb completas actualizadas: %d colecciones.%n", updated);
                }
                case "refresh-metadata" -> {
                    int updated = new TmdbEnrichmentService().refreshMetadata(repository, System.getenv("TMDB_API_TOKEN"));
                    repository.commit();
                    System.out.printf("Metadatos y cast TMDb actualizados: %d películas.%n", updated);
                }
                case "refresh-presentation" -> {
                    int updated = new TmdbEnrichmentService().refreshPresentation(repository, System.getenv("TMDB_API_TOKEN"));
                    repository.commit();
                    System.out.printf("Presentación, reparto completo y vídeos TMDb actualizados: %d películas.%n", updated);
                }
                case "refresh-titles" -> {
                    int updated = new TmdbEnrichmentService().refreshTitles(repository, System.getenv("TMDB_API_TOKEN"));
                    repository.commit();
                    System.out.printf("Títulos TMDb actualizados: %d películas.%n", updated);
                }
                case "normalize-title-variants" -> {
                    int retained = repository.normalizeTitleVariants();
                    repository.commit();
                    System.out.printf("Variantes conservadas: %d. Se identificaron como principales inventario, título internacional y título original.%n", retained);
                }
                case "refresh-ratings" -> {
                    int updated = new TmdbEnrichmentService().refreshRatings(repository, System.getenv("TMDB_API_TOKEN"));
                    repository.commit();
                    System.out.printf("Ratings TMDb actualizados: %d películas.%n", updated);
                }
                case "refresh-director-profiles" -> {
                    int updated = new TmdbEnrichmentService().refreshSummitDirectorProfiles(repository, System.getenv("TMDB_API_TOKEN"));
                    repository.commit();
                    System.out.printf("Perfiles de directores actualizados: %d directores.%n", updated);
                }
                case "refresh-source-link-metadata" -> {
                    int updated = repository.refreshSourceLinkMetadata();
                    repository.commit();
                    System.out.printf("Metadatos extraídos de enlaces: %d URLs.%n", updated);
                }
                case "sync-jellyfin" -> {
                    String token = Files.readString(Path.of(required(options, "token-file"))).trim();
                    var result = new JellyfinSyncService().sync(repository, required(options, "url"), required(options, "parent-id"), token);
                    repository.commit();
                    System.out.printf("Jellyfin: %d ítems; coincidencias TMDb %d, IMDb %d, título+año único %d; catálogo disponible %d, faltante %d.%n",
                            result.jellyfinItems(), result.tmdbMatches(), result.imdbMatches(), result.titleYearMatches(), result.catalogAvailable(), result.catalogMissing());
                }
                case "import-editorial-collections" -> {
                    int count = new EditorialCollectionImporter().importFile(Path.of(required(options, "input")), repository);
                    repository.commit();
                    System.out.printf("Colecciones editoriales importadas: %d.%n", count);
                }
                case "export-html" -> {
                    new HtmlExporter().export(Path.of(required(options, "output")), repository,
                            options.containsKey("baseline") ? Path.of(options.get("baseline")) : null,
                            options.containsKey("reconcile-collection") ? Integer.valueOf(options.get("reconcile-collection")) : null);
                    System.out.println("HTML exportado.");
                }
                case "export-static" -> { new StaticSiteExporter().export(Path.of(required(options, "output")), repository); System.out.println("Sitio estático exportado."); }
                case "export-unresolved" -> {
                    int count = new UnresolvedReportExporter().export(Path.of(required(options, "output")), repository);
                    System.out.printf("Reporte de pendientes exportado: %d películas.%n", count);
                }
                case "export-overrides-template" -> {
                    int count = new TmdbOverrides().exportTemplate(Path.of(required(options, "output")), repository);
                    System.out.printf("Plantilla de overrides exportada: %d películas.%n", count);
                }
                case "apply-overrides" -> {
                    var result = new TmdbOverrides().apply(Path.of(required(options, "input")), repository, System.getenv("TMDB_API_TOKEN"));
                    repository.commit();
                    System.out.printf("Overrides TMDb: %d aplicados, %d vacíos, %d no resueltos.%n", result.applied(), result.skipped(), result.unresolved());
                }
                case "verify" -> {
                    var stats = repository.statistics();
                    System.out.printf("Películas: %d%nEnlaces: %d%nMetadatos por enlace: %d%nCategorías: %d%nAsignaciones: %d%nMetadatos: %d%nCoincidencias externas: %d%nCréditos de cast: %d%nPremios: %d%nVariantes de título: %d%nRatings TMDb: %d%nIntegridad SQLite: %s%n",
                            stats.movies(), stats.sourceLinks(), stats.sourceLinkMetadata(), stats.categories(), stats.assignments(), stats.metadata(), stats.externalMatches(), stats.castCredits(), stats.awards(), stats.titleVariants(), stats.tmdbRatings(), repository.integrityCheck());
                }
                default -> usage();
            }
        }
    }
    private static Map<String, String> options(String[] args) { Map<String,String> values = new HashMap<>(); for (int i=1;i<args.length;i+=2) { if (!args[i].startsWith("--") || i+1>=args.length) throw new IllegalArgumentException("Opciones inválidas"); values.put(args[i].substring(2),args[i+1]); } return values; }
    private static String required(Map<String,String> options,String key) { String value=options.get(key); if(value==null||value.isBlank()) throw new IllegalArgumentException("Falta --"+key); return value; }
    private static void usage() { System.out.println("Base única: data/Club HD 2026.sqlite. Comandos: import --source <html> | import-curated --curated <md> | enrich [--limit <n>] | retry-unresolved [--limit <n>] | refresh-collections | refresh-collection-members | refresh-metadata | refresh-presentation | refresh-ratings | refresh-director-profiles | sync-jellyfin --url <URL> --parent-id <ID> --token-file <archivo> | load-imdb-ratings --ratings <tsv.gz> | import-editorial-collections --input <json> | apply-overrides --input <csv> | export-unresolved --output <csv> | export-overrides-template --output <csv> | verify. Exportación V1/V2: python -m tools.python.catalog.export_embedded_catalog"); }
}
