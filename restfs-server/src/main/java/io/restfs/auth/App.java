package io.restfs.auth;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import io.restfs.file.FileVisibility;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class App {
    @TableId(type = IdType.INPUT)
    private String appId;
    private String appName;
    private String secretCiphertext;
    private String permissions;
    private FileVisibility defaultVisibility;
    private Long maxSize;
    private AppRegistry.Status status;
    private AppRegistry.WebdavMode webdavMode;
}
