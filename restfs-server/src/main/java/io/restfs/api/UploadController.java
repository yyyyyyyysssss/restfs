package io.restfs.api;

import io.restfs.file.FileMetadata;
import io.restfs.file.FileService;
import io.restfs.upload.UploadRequest;
import io.restfs.upload.UploadService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.net.URI;

@RestController
@RequestMapping("/api/v1/uploads")
@RequiredArgsConstructor
public class UploadController {
    private final UploadService uploads;
    private final FileService files;

    @PostMapping
    public ResponseEntity<UploadService.Progress> create(@Valid @RequestBody UploadRequest input,
            @RequestHeader(value = "Idempotency-Key", required = false) String requestKey) {
        var task = uploads.start(input, requestKey);
        String id = task.getUploadId();
        io.restfs.support.RequestLog.resource(id);
        return ResponseEntity.created(URI.create("/api/v1/uploads/" + id)).body(uploads.progress(task));
    }

    @PutMapping(value = "/{id}/parts/{number}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public UploadService.Receipt putPart(@PathVariable String id, @PathVariable int number,
                                         @RequestPart("file") MultipartFile file,
                                         @RequestHeader(value = "X-Part-SHA256", required = false) String checksum) {
        io.restfs.support.RequestLog.resource(id);
        return uploads.writeAsync(id, number, file, checksum);
    }

    @GetMapping("/{id}")
    public UploadService.Progress progress(@PathVariable String id) {
        return uploads.progress(id);
    }

    @PostMapping("/{id}/complete")
    public FileMetadata complete(@PathVariable String id) {
        io.restfs.support.RequestLog.resource(id);
        return FileMetadata.from(uploads.complete(id), files);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancel(@PathVariable String id) {
        uploads.cancel(id);
    }
}
