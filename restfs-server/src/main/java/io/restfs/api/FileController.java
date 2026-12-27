package io.restfs.api;

import io.restfs.access.FileAccessHandler;
import io.restfs.auth.Access;
import io.restfs.image.ThumbnailRequest;
import io.restfs.image.ThumbnailService;
import io.restfs.access.SignedUrlService;
import io.restfs.file.FileMetadata;
import io.restfs.file.FileVisibility;
import io.restfs.file.FileObject;
import io.restfs.file.FileService;
import io.restfs.storage.StorageRegistry;
import io.restfs.upload.UploadService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.net.URI;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class FileController {
    private final FileService files;
    private final ThumbnailService thumbnails;
    private final UploadService uploads;
    private final FileAccessHandler access;
    private final SignedUrlService links;

    private final StorageRegistry registry;

    @GetMapping("/upload-capabilities")
    public UploadService.Capabilities capabilities(@RequestParam(required=false) String space) {
        Access.current().select(space);
        return uploads.capabilities();
    }

    @GetMapping("/storages")
    public Access.Spaces storages() {
        return Access.current().spaces(registry.ids());
    }

    @PostMapping(value = "/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<FileMetadata> upload(@RequestPart("file") MultipartFile file,
                                           @RequestHeader(value = "Idempotency-Key", required = false) String requestKey,
                                           @RequestHeader(value = "X-Checksum-SHA256", required = false) String checksum,
                                           @RequestParam(required = false) String space,
                                           @RequestParam(required = false) String bucket,
                                           @RequestParam(required = false) String storageId,
                                           @RequestParam(required = false) FileVisibility visibility) {
        if (bucket != null || storageId != null) throw ApiException.invalid("Specify only space");
        Access.current().select(space);
        var stored = uploads.simple(file, null, null, requestKey, checksum, visibility == null ? Access.current().defaultVisibility() : visibility);
        io.restfs.support.RequestLog.resource(stored.getFileId());
        return ResponseEntity.created(URI.create("/api/v1/files/" + stored.getFileId())).body(FileMetadata.from(stored, files));
    }

    @GetMapping("/files/{id}")
    public FileMetadata metadata(@PathVariable String id) {
        return FileMetadata.from(files.get(id), files);
    }

    public record Lookup(@NotNull @Pattern(regexp = "[a-f0-9]{64}") String checksum, @NotNull @PositiveOrZero Long size,
                         @Null String bucket, @Null String storageId, String space) {
    }

    public record Match(boolean found, String fileId) {
    }

    @PostMapping("/files/check")
    public Match check(@Valid @RequestBody Lookup input) {
        Access.current().select(input.space());
        return files.find(input.checksum(), input.size(), null, null).map(file -> new Match(true, file.getFileId()))
                .orElseGet(() -> new Match(false, null));
    }

    @DeleteMapping("/files/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable String id) {
        files.delete(id);
    }

    @GetMapping("/files/{id}/content")
    public ResponseEntity<StreamingResponseBody> content(@PathVariable String id, HttpServletRequest request,
                                                         @RequestParam(defaultValue = "false") boolean download) {
        return read(request, files.get(id), download, false, thumbnail(request));
    }

    public record SignRequest(@Min(1) @Max(604800) int expiresIn, String thumbnail, String format) {
    }

    @PostMapping("/files/{id}/signed-urls")
    @ResponseStatus(HttpStatus.CREATED)
    public SignedUrlService.Link sign(@PathVariable String id, @Valid @RequestBody SignRequest options) {
        return links.create(id, options.expiresIn(), ThumbnailRequest.parse(options.thumbnail(), options.format()));
    }

    @GetMapping("/signed/{token}")
    public ResponseEntity<StreamingResponseBody> signed(HttpServletRequest request,
                                                        @RequestParam(defaultValue = "false") boolean download) {
        var variant = thumbnail(request);
        return read(request, links.verify(variant), download, true, variant);
    }

    private ThumbnailRequest thumbnail(HttpServletRequest request) {
        return ThumbnailRequest.parse(single(request, "thumbnail"), single(request, "format"));
    }

    private String single(HttpServletRequest request, String name) {
        var values = request.getParameterValues(name);
        if (values == null) return null;
        if (values.length != 1) throw ApiException.invalid("Specify only one " + name);
        return values[0];
    }

    private ResponseEntity<StreamingResponseBody> read(HttpServletRequest request, FileObject file,
                                                        boolean download, boolean signed, ThumbnailRequest variant) {
        if (variant != null && file.getExternalPath() != null) throw ApiException.invalid("No thumbnail for referenced file");
        if (variant == null) return access.read(request, file, download, signed);
        var thumbnail = thumbnails.get(file, variant);
        return access.read(request, thumbnail.file(), download, signed, thumbnail.generated());
    }
}
