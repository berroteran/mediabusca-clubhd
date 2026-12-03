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
        Path database = Path.of(options.getOrDefault("db", "private/identity-work/identity-work.sqlite"));
        CompactCatalogRepository.rejectInterfaceOutput(database);
        for (String option : java.util.List.of("report", "output")) {
            if (options.containsKey(option)) CompactCatalogRepository.rejectInterfaceOutput(Path.of(options.get(option)));
        }
        IdentityWorkStore.maintenanceIdentity(database.toRealPath());
        if (java.util.Set.of("migrate-links", "normalize-title-variants", "refresh-titles", "classify", "reset-classifications",
                "restore-summit-directors", "export-html", "export-static", "refresh-source-link-metadata").contains(command))
            throw new IllegalArgumentException("Comando retirado: depende de datos que no forman parte del catálogo compacto.");
        if (options.containsKey("since")) throw new IllegalArgumentException("El catálogo compacto no conserva historial de cambios; omite --since.");
        if (java.util.Set.of("enrich", "retry-unresolved").contains(command)) {
            options.putIfAbsent("work-db", database.toString());
            if(command.equals("retry-unresolved"))options.put("retry-review","true");
            identityWork("resolve-identities",database,options);
            return;
        }
        if (java.util.Set.of("resolve-identities", "identity-report", "select-identity", "apply-identities").contains(command)) {
            identityWork(command, database, options);
            return;
        }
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

    private static void identityWork(String command, Path database, Map<String,String> options) throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        Path workPath = Path.of(options.getOrDefault("work-db", database.toString()));
        if (!Files.isSameFile(workPath, database))
            throw new IllegalArgumentException("La cola de identidad debe quedar en la base intermedia.");
        var postScope=options.containsKey("post-scope")?json.readTree(Files.readString(Path.of(options.get("post-scope")))):null;
        boolean includeDeferred=Boolean.parseBoolean(options.getOrDefault("include-deferred","false"));
        if(postScope!=null)for(var row:postScope.path("works"))includeDeferred|=row.path("includeCommercialMontage").asBoolean();
        try(var work=new com.clubhd.catalog.service.IdentityWorkStore(database,workPath,includeDeferred)) {
            if(command.equals("resolve-identities")) {
                java.util.Set<Long> conflicts=new java.util.LinkedHashSet<>();
                for(String id:options.getOrDefault("conflict-ids","").split(","))if(!id.isBlank())conflicts.add(Long.parseLong(id.trim()));
                if(options.containsKey("pending-file"))for(var row:json.readTree(Files.readString(Path.of(options.get("pending-file")))))
                    if("CATALOG_ID_CONFLICT".equals(row.path("identificationState").asText()))for(var id:row.path("movieIds"))conflicts.add(id.asLong());
                java.util.Set<String> selectedKeys=new java.util.LinkedHashSet<>();
                if(postScope!=null)for(var row:postScope.path("works")) {
                    for(var key:row.path("workKeys"))selectedKeys.add(key.asText());
                    if(row.path("reason").asText().contains("CONFLICT"))for(var id:row.path("movieIds"))conflicts.add(id.asLong());
                }
                int queued=work.refresh(conflicts);
                if(postScope!=null)for(var row:postScope.path("works"))for(var key:row.path("workKeys")) {
                    var item=work.find(key.asText()).orElseThrow(()->new IllegalArgumentException("Scope work missing: "+key.asText()));
                    for(var pair:row.path("confirmedBadPairs")) {
                        var nomination=json.createObjectNode();nomination.put("origin",pair.path("basis").asText("Confirmed source/provider conflict"));
                        if(pair.hasNonNull("imdbId"))nomination.put("rejectedImdbId",pair.path("imdbId").asText());
                        if(pair.hasNonNull("tmdbId"))nomination.put("rejectedTmdbId",pair.path("tmdbId").asInt());
                        nomination.set("sourceUrls",row.path("sourceUrls"));
                        work.logAttempt(item.key(),"DISCOVERY","Reviewed scope negative identity","NOMINATED",nomination.toString());
                    }
                }
                if(options.containsKey("import-work")) {
                    Path sourceWork=Path.of(options.get("import-work")).toRealPath();
                    if(sourceWork.equals(database.toRealPath()))throw new IllegalArgumentException("Import source must be an auxiliary work database");
                    try(var c=java.sql.DriverManager.getConnection("jdbc:sqlite:"+sourceWork.toUri()+"?mode=ro");var q=c.createStatement();var r=q.executeQuery("SELECT work_key,source_json,status,reason FROM work_item WHERE active=1")) {
                        while(r.next()) {
                            var target=work.find(r.getString(1));if(target.isEmpty())continue;
                            var old=json.treeToValue(json.readTree(r.getString(2)).path("item"),com.clubhd.catalog.service.IdentityWorkStore.WorkItem.class);
                            var fresh=target.get();
                            if(!java.util.Objects.equals(old.movieId(),fresh.movieId())||!old.linkIds().equals(fresh.linkIds())||!old.urls().equals(fresh.urls())||!old.sourceTitles().equals(fresh.sourceTitles())||!old.sourceYears().equals(fresh.sourceYears())||!java.util.Objects.equals(old.oldImdbId(),fresh.oldImdbId())||!java.util.Objects.equals(old.oldTmdbId(),fresh.oldTmdbId()))continue;
                            var retained=new java.util.ArrayList<com.fasterxml.jackson.databind.JsonNode>();
                            try(var p=c.prepareStatement("SELECT candidate_json FROM candidate WHERE work_key=? ORDER BY position")) {p.setString(1,old.key());try(var cr=p.executeQuery()){while(cr.next())retained.add(json.readTree(cr.getString(1)));}}
                            String state=r.getString(3);if(state.equals("APPLIED"))continue;
                            work.saveOutcome(fresh,state,retained,r.getString(4));
                            work.logAttempt(fresh.key(),"IMPORT_WORK",sourceWork.toString(),"RETAINED",json.writeValueAsString(Map.of("sourceFingerprint",old.fingerprint(),"targetFingerprint",fresh.fingerprint())));
                        }
                    }
                }
                String token=options.containsKey("token-file")?Files.readString(Path.of(options.get("token-file"))):System.getenv("TMDB_API_TOKEN");
                Path index=options.containsKey("imdb-index")?Path.of(options.get("imdb-index")):null;
                Path hints=options.containsKey("hints")?Path.of(options.get("hints")):null;
                try(var resolver=new com.clubhd.catalog.service.IdentityResolutionService(work,token,index,hints)) {
                    resolver.selectWorkKeys(selectedKeys);
                    if(Boolean.parseBoolean(options.getOrDefault("scan-posts","false")))System.out.println(json.writeValueAsString(Map.of("sourcePostScan",resolver.scanPosts())));
                    System.out.println(json.writeValueAsString(Map.of("queued",queued,"outcomes",resolver.resolve(Integer.parseInt(options.getOrDefault("limit","100000")),Boolean.parseBoolean(options.getOrDefault("retry-review","false")),Boolean.parseBoolean(options.getOrDefault("recheck-all","false"))))));
                }
            } else if(command.equals("select-identity")) {
                var item=work.find(required(options,"key")).orElseThrow(()->new IllegalArgumentException("Unknown work key"));
                String tmdb=options.get("tmdb-id"),imdb=options.get("imdb-id");
                if((tmdb==null)==(imdb==null))throw new IllegalArgumentException("Select exactly one --tmdb-id or --imdb-id");
                var candidates=work.loadCandidates(item.key());
                var selected=candidates.stream().filter(c->tmdb!=null?c.path("tmdbId").asText().equals(tmdb):c.path("imdbId").asText().equals(imdb)).toList();
                if(selected.size()!=1)throw new IllegalArgumentException("Selection must reference one retained provider candidate");
                if("PROVEN_ID_CONFLICT".equals(selected.getFirst().path("reason").asText()))throw new IllegalArgumentException("This identity was already rejected by source/provider review");
                String basis=required(options,"basis");if(basis.isBlank())throw new IllegalArgumentException("Review basis required");
                for(var c:candidates)((com.fasterxml.jackson.databind.node.ObjectNode)c).put("validation","REVIEW");
                var chosen=(com.fasterxml.jackson.databind.node.ObjectNode)selected.getFirst();
                String state=chosen.path("tmdbId").asInt()>0?"CONFIRMED":"IMDB_ONLY";
                chosen.put("validation",state);chosen.put("reviewBasis",basis);
                work.logAttempt(item.key(),"REVIEW",basis,"SELECTED",chosen.toString());
                work.saveOutcome(item,state,candidates,"Explicit candidate selection: "+basis);
            } else if(command.equals("apply-identities")) {
                System.out.println(json.writeValueAsString(com.clubhd.catalog.service.IdentityCatalogApplier.apply(database,work,options.get("key"))));
            }
            Path report=options.containsKey("report")?Path.of(options.get("report")):workPath.toAbsolutePath().resolveSibling("identity-review.html");
            com.clubhd.catalog.service.IdentityResolutionService.report(work,report);
            var counts=new java.util.TreeMap<String,Integer>();for(var item:work.all())counts.merge(item.status(),1,Integer::sum);
            System.out.println(json.writeValueAsString(Map.of("workDatabase",workPath.toAbsolutePath().toString(),"states",counts,"report",report.toString())));
        }
    }
    private static Map<String, String> options(String[] args) { Map<String,String> values = new HashMap<>(); for (int i=1;i<args.length;i+=2) { if (!args[i].startsWith("--") || i+1>=args.length) throw new IllegalArgumentException("Opciones inválidas"); values.put(args[i].substring(2),args[i+1]); } return values; }
    private static String required(Map<String,String> options,String key) { String value=options.get(key); if(value==null||value.isBlank()) throw new IllegalArgumentException("Falta --"+key); return value; }
    private static void usage() {
        System.out.println("Mantenimiento en private/identity-work/identity-work.sqlite: "
                + "resolve-identities | identity-report | select-identity | apply-identities | "
                + "refresh-metadata | refresh-presentation | refresh-ratings | sync-jellyfin | verify. "
                + "Publicación V1/V2: Actualizar-Datos.bat publish-interface");
    }
}
