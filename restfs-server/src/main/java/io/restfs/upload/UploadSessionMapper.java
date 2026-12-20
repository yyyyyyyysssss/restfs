package io.restfs.upload;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Update;
import java.time.LocalDateTime;

@Mapper
public interface UploadSessionMapper extends BaseMapper<UploadSession> {
    // The first update also detects the final part without a SELECT or relying on arrival order.
    @Update("""
            UPDATE upload_session
            SET status=#{active}, uploaded_parts=uploaded_parts+1, uploaded_bytes=uploaded_bytes+#{size},
                expires_at=#{expires}, updated_at=#{now}
            WHERE id=#{id} AND status IN (#{pending},#{active}) AND uploaded_parts < total_parts-1
            """)
    int advance(long id, long size, LocalDateTime now, LocalDateTime expires, UploadStatus pending, UploadStatus active);

    @Update("""
            UPDATE upload_session
            SET status=#{active}, uploaded_parts=total_parts, uploaded_bytes=total_size,
                expires_at=#{expires}, updated_at=#{now}
            WHERE id=#{id} AND status IN (#{pending},#{active}) AND uploaded_parts=total_parts-1
                AND uploaded_bytes+#{size}=total_size
            """)
    int finish(long id, long size, LocalDateTime now, LocalDateTime expires, UploadStatus pending, UploadStatus active);
}
