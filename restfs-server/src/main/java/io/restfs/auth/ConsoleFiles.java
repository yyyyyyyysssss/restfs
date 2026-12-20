package io.restfs.auth;

import io.restfs.api.ApiException;
import io.restfs.file.*;
import io.restfs.image.ThumbnailRequest;
import io.restfs.upload.UploadService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

import static io.restfs.auth.AppRegistry.Permission.*;

@RestController
@RequestMapping("/api/v1/admin")
@RequiredArgsConstructor
class ConsoleFiles {
    private final JdbcTemplate db;
    private final AppRegistry apps;
    private final FileService files;
    private final UploadService uploads;

    record Page(List<Map<String,Object>> items, Long next) {}

    private static final String FIELDS = """
            f.id AS cursor_id,f.file_id AS id,f.app_id,f.original_name AS filename,f.content_type,
            f.external_path,f.storage_id,f.bucket_name AS bucket,f.file_size AS size,f.subject,f.visibility,
            f.created_at,f.checksum,f.etag,f.status
            """;

    private static final Map<String,String> KINDS = Map.of(
            "image","f.content_type LIKE 'image/%'", "video","f.content_type LIKE 'video/%'",
            "audio","f.content_type LIKE 'audio/%'",
            "document","(f.content_type LIKE 'text/%' OR f.content_type LIKE 'application/pdf%' OR "
                    + "f.content_type LIKE 'application/vnd.%' OR f.content_type LIKE 'application/msword%')");

    @GetMapping("/files")
    Page browse(@RequestParam Map<String,String> filters) { return page(filters,false); }

    @GetMapping("/uploads")
    Page sessions(@RequestParam Map<String,String> filters) { return page(filters,true); }

    private Page page(Map<String,String> filters, boolean tasks) {
        StringBuilder sql = new StringBuilder(tasks ? """
                SELECT f.id AS cursor_id,f.app_id,f.upload_id AS id,f.original_name AS filename,f.total_size AS size,
                f.uploaded_parts,f.uploaded_bytes,f.total_parts,f.status,f.created_at,f.expires_at,
                f.storage_id,f.bucket_name AS bucket FROM upload_session f WHERE 1=1
                """ : "SELECT " + FIELDS + " FROM file_object f WHERE f.status='READY'");
        List<Object> params = new ArrayList<>();
        boolean ascending = "asc".equals(filters.get("order"));
        if (filters.containsKey("cursor")) {
            try { params.add(Long.parseLong(filters.get("cursor"))); }
            catch (NumberFormatException e) { throw ApiException.invalid("Invalid cursor"); }
            sql.append(ascending ? " AND f.id>?" : " AND f.id<?");
        }
        var allowed = Map.of("appId","app_id","bucket","bucket_name","storageId","storage_id",
                tasks ? "status" : "visibility",tasks ? "status" : "visibility");
        allowed.forEach((key,column) -> {
            String value = filters.get(key);
            if (value != null && !value.isBlank()) {
                sql.append(" AND f.").append(column).append("=?");
                params.add(value);
            }
        });
        String kind = filters.getOrDefault("kind","");
        if (KINDS.containsKey(kind)) sql.append(" AND ").append(KINDS.get(kind));
        if (kind.equals("other")) sql.append(" AND NOT (").append(String.join(" OR ", KINDS.values())).append(")");
        String q = filters.getOrDefault("q","").strip();
        if (!q.isEmpty()) {
            if (q.length() > 512) throw ApiException.invalid("Search too long");
            sql.append(tasks ? " AND (f.upload_id=?" : " AND (f.file_id=?");
            sql.append(" OR f.original_name LIKE ? ESCAPE '!')");
            params.add(q);
            params.add(q.replace("!","!!").replace("%","!%").replace("_","!_") + "%");
        }
        sql.append(ascending ? " ORDER BY f.id ASC LIMIT 51" : " ORDER BY f.id DESC LIMIT 51");
        var rows = db.queryForList(sql.toString(),params.toArray());
        var items = rows.subList(0,Math.min(50,rows.size()));
        if (!tasks) {
            Map<String,Optional<AppRegistry.App>> signers = new HashMap<>();
            for (var row : items) {
                if (row.get("external_path") != null || !row.get("content_type").toString().startsWith("image/")) continue;
                String appId = (String) row.get("app_id");
                String fileId = (String) row.get("id");
                if ("PUBLIC".equals(row.get("visibility"))) {
                    row.put("thumbnail","/api/v1/files/" + fileId + "/content?thumbnail=small");
                    continue;
                }
                var signer = signers.computeIfAbsent(appId,key -> {
                    try { return Optional.of(apps.requireActive(key)); }
                    catch (ApiException ex) { return Optional.empty(); }
                });
                if (signer.isEmpty()) continue;
                var app = signer.get();
                if (app.permissions().containsAll(Set.of(READ,SIGN)) && app.allows((String) row.get("storage_id"), (String) row.get("bucket"))) {
                    row.put("thumbnail",signed(app,fileId,ThumbnailRequest.parse("small",null),900));
                }
            }
        }
        return new Page(items,rows.size()>50 ? ((Number) items.getLast().get("cursor_id")).longValue() : null);
    }

    @GetMapping("/files/{id}")
    Map<String,Object> detail(@PathVariable String id) {
        return db.queryForList("SELECT "+FIELDS+" FROM file_object f WHERE f.file_id=? AND f.status='READY'", id)
                .stream().findFirst().orElseThrow(() -> ApiException.missing("File"));
    }

    private String signed(AppRegistry.App app,String id, ThumbnailRequest variant, int seconds) {
        var token = new Access(app,null).downloadToken(id, variant == null ? "*" : variant.scope(),
                Instant.now(),seconds);
        return "/api/v1/signed/" + token + (variant == null ? "" : variant.query());
    }

    record Sign(@Min(1) @Max(604800) int expiresIn,String thumbnail,String format,Boolean download) {}

    @PostMapping("/files/{id}/signed-urls")
    Map<String,Object> sign(@PathVariable String id,@Valid @RequestBody Sign input) {
        var file = files.get(id);
        var app = apps.requireActive(file.getAppId());
        new Access(app,null).file(file);
        var variant = ThumbnailRequest.parse(input.thumbnail(),input.format());
        String path = signed(app,id,variant,input.expiresIn());
        if (Boolean.TRUE.equals(input.download())) path += (variant == null ? "?" : "&") + "download=true";
        return Map.of("url",path,"expiresAt",Instant.now().plusSeconds(input.expiresIn()));
    }

    record Lookup(@NotBlank String appId,@Pattern(regexp="[a-f0-9]{64}") @NotNull String checksum,
                  @PositiveOrZero long size,@NotBlank String bucket,@NotNull String storageId) {}

    @PostMapping("/files/check")
    FileMetadata check(@Valid @RequestBody Lookup input) {
        var access = new Access(apps.requireActive(input.appId()),null);
        access.permit(CHECK);
        access.backend(input.storageId(),input.bucket());
        var ids = db.queryForList("""
                SELECT file_id FROM file_object WHERE app_id=? AND checksum_algorithm='SHA-256' AND checksum=?
                AND file_size=? AND bucket_name=? AND storage_id=? AND status='READY' LIMIT 1
                """,String.class,input.appId(),input.checksum(),input.size(),input.bucket(),input.storageId());
        return ids.isEmpty() ? null : FileMetadata.from(files.get(ids.getFirst()),files);
    }

    @DeleteMapping("/files/{id}")
    void delete(@PathVariable String id) { files.delete(id); }

    record Batch(@NotEmpty @Size(max=100) List<@NotBlank String> ids) {}

    @PostMapping("/files/batch-delete")
    Map<String,Object> batch(@Valid @RequestBody Batch input) {
        var failures = new ArrayList<String>();
        for (var id : input.ids()) {
            try { files.delete(id); }
            catch (RuntimeException ex) { failures.add(id); }
        }
        return Map.of("failed",failures);
    }

    @GetMapping("/uploads/{id}")
    UploadService.Progress session(@PathVariable String id) { return uploads.progress(id); }

    @DeleteMapping("/uploads/{id}")
    void cancel(@PathVariable String id) { uploads.cancel(id); }
}
