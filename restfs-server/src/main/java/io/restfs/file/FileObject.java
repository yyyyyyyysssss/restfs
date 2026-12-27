package io.restfs.file;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import io.restfs.storage.ObjectKey;
import lombok.Getter;
import lombok.Setter;
import java.time.LocalDateTime;

@Getter
@Setter
public class FileObject {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String fileId;
    private String appId;
    private String spaceCode;
    private String subject;
    private FileVisibility visibility;
    private String requestKey;
    private String storageId;
    private String bucketName;
    private String objectKey;
    private String externalPath;
    private String originalName;
    private String contentType;
    private Long fileSize;
    private String etag;
    private ChecksumAlgorithm checksumAlgorithm;
    private String checksum;
    private LocalDateTime checksumDueAt;
    private FileStatus status;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public ObjectKey location() {
        return new ObjectKey(bucketName, objectKey, externalPath, appId);
    }
}
