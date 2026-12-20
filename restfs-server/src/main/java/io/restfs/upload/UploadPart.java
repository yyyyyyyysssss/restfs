package io.restfs.upload;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import lombok.Getter;
import lombok.Setter;
import java.time.LocalDateTime;

@Getter
@Setter
public class UploadPart {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long taskId;
    private Integer partNumber;
    private Long partSize;
    private String etag;
    private String checksum;
    private PartStatus status;
    private String leaseId;
    private LocalDateTime leaseUntil;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
