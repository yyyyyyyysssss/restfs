package io.restfs.storage;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class StorageInstance {
    @TableId(type = IdType.INPUT)
    private String storageId;
    private String name;
    private StorageType storageType;
    private String configCiphertext;
    private Boolean enabled;
    private Boolean isDefault;
    private Long version;
}
