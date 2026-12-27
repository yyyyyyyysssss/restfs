package io.restfs.upload;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.FieldStrategy;
import io.restfs.file.FileVisibility;
import io.restfs.storage.ObjectKey;
import lombok.Getter;
import lombok.Setter;
import java.time.LocalDateTime;

@Getter
@Setter
public class UploadSession {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String uploadId;
    private String appId;
    private String subject;
    private FileVisibility visibility;
    private String requestKey;
    private String spaceCode;
    private String expectedChecksum;
    private Long fileObjectId;
    private String storageId;
    private String bucketName;
    private String objectKey;
    private String storageUploadId;
    private String originalName;
    private String contentType;
    private Long totalSize;
    private Integer totalParts;
    private Integer partSize;
    private Integer uploadedParts;
    private Long uploadedBytes;
    private UploadStatus status;
    private LocalDateTime expiresAt;
    private Integer mergeAttempts;
    private LocalDateTime mergeStartedAt;
    private LocalDateTime completedAt;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String errorMessage;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String leaseId;
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private LocalDateTime leaseUntil;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public ObjectKey location() {
        return new ObjectKey(bucketName, objectKey, null, appId);
    }
}
