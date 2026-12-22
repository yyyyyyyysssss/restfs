package io.restfs.auth;

import io.restfs.api.ApiException;
import io.restfs.file.*;
import io.restfs.image.ThumbnailRequest;
import io.restfs.upload.UploadService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

import static io.restfs.auth.AppRegistry.Permission.*;

@RestController
@lombok.extern.slf4j.Slf4j
@RequestMapping("/api/v1/admin")
@RequiredArgsConstructor
class ConsoleFiles {
    private final ConsoleMapper queries;
    private final AppRegistry apps;
    private final FileService files;
    private final UploadService uploads;

    record Page(List<Map<String,Object>> items, Long next) {}

    @GetMapping("/files")
    Page browse(@RequestParam Map<String,String> filters) { return page(filters,false); }

    @GetMapping("/uploads")
    Page sessions(@RequestParam Map<String,String> filters) { return page(filters,true); }

    private Page page(Map<String,String> filters, boolean tasks) {
        Long cursor = null;
        if (filters.containsKey("cursor")) {
            try { cursor = Long.parseLong(filters.get("cursor")); }
            catch (NumberFormatException e) { throw ApiException.invalid("Invalid cursor"); }
        }
        String q = filters.getOrDefault("q","").strip();
        if (q.length() > 512) throw ApiException.invalid("Search too long");
        var query = new ConsoleMapper.Search(tasks, "asc".equals(filters.get("order")), cursor, filters,
                q, q.replace("!","!!").replace("%","!%").replace("_","!_") + "%");
        var rows = queries.page(query);
        var items = rows.subList(0,Math.min(50,rows.size()));
        if (!tasks) {
            Map<String,Optional<AppRegistry.Principal>> signers = new HashMap<>();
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
        return queries.detail(id).orElseThrow(() -> ApiException.missing("File"));
    }

    private String signed(AppRegistry.Principal app,String id, ThumbnailRequest variant, int seconds) {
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
        var id = queries.findFile(input.appId(), input.checksum(), input.size(), input.bucket(), input.storageId());
        return id == null ? null : FileMetadata.from(files.get(id), files);
    }

    @DeleteMapping("/files/{id}")
    void delete(@PathVariable String id) { files.delete(id); }

    record Batch(@NotEmpty @Size(max=100) List<@NotBlank String> ids) {}

    @PostMapping("/files/batch-delete")
    Map<String,Object> batch(@Valid @RequestBody Batch input) {
        var failures = new ArrayList<String>();
        for (var id : input.ids()) {
            try { files.delete(id); }
            catch (RuntimeException ex) {
                log.warn("Console deletion failed for file {}", id, ex);
                failures.add(id);
            }
        }
        return Map.of("failed",failures);
    }

    @GetMapping("/uploads/{id}")
    UploadService.Progress session(@PathVariable String id) { return uploads.progress(id); }

    @DeleteMapping("/uploads/{id}")
    void cancel(@PathVariable String id) { uploads.cancel(id); }
}
