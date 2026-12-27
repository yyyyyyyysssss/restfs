package io.restfs.auth;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import io.restfs.api.ApiException;
import io.restfs.file.FileObject;
import io.restfs.file.FileObjectMapper;
import io.restfs.file.FileVisibility;
import io.restfs.storage.StorageRegistry;
import io.restfs.storage.StorageType;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/admin/storages/{id}/objects")
@RequiredArgsConstructor
class ConsoleReferences {
    private final AppRegistry apps;
    private final StorageRegistry registry;
    private final StorageExplorer explorer;
    private final FileObjectMapper files;

    record Reference(String appId, String bucket, String path) {}

    @PostMapping("/import")
    Map<String,String> link(@PathVariable String id, @RequestBody Reference ref) {
        if (ref.appId == null || ref.bucket == null) throw ApiException.invalid("Application and bucket required");
        var app = new Access(apps.requireActive(ref.appId), null);
        app.permit(AppRegistry.Permission.UPLOAD);
        app.permit(AppRegistry.Permission.READ);
        app.backend(id, ref.bucket);
        return explorer.withObject(id, ref.bucket, ref.path, () -> importFile(id, ref, app));
    }

    private Map<String,String> importFile(String id, Reference ref, Access app) {
        var file = explorer.describe(id, ref.bucket, ref.path);
        if (registry.require(id).type() == StorageType.SMB) {
            // SMB paths are case insensitive, including on databases with case-sensitive keys.
            var paths = files.selectList(Wrappers.lambdaQuery(FileObject.class)
                    .select(FileObject::getExternalPath).eq(FileObject::getStorageId, id)
                    .eq(FileObject::getBucketName, ref.bucket).isNotNull(FileObject::getExternalPath));
            if (paths.stream().anyMatch(row -> row.getExternalPath().equalsIgnoreCase(ref.path)))
                throw ApiException.conflict("File already imported");
        }
        if (file.getOriginalName().length() > 512)
            throw ApiException.invalid("Filename exceeds 512 characters");
        app.upload(Access.Mode.SIMPLE, id, ref.bucket, file.getFileSize(), file.getContentType(), FileVisibility.PRIVATE);
        file.setAppId(ref.appId);
        try {
            files.insert(file);
        } catch (DuplicateKeyException duplicate) {
            throw ApiException.conflict("File already imported");
        }
        return Map.of("fileId", file.getFileId());
    }
}
