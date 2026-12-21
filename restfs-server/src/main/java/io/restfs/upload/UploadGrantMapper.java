package io.restfs.upload;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;

import java.time.LocalDateTime;

@Mapper
public interface UploadGrantMapper extends BaseMapper<UploadGrant> {
    @Delete("DELETE FROM upload_grant WHERE expires_at < #{cutoff} LIMIT #{batch}")
    int deleteExpired(LocalDateTime cutoff, int batch);
}
