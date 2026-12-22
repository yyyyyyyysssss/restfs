package io.restfs.upload;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Insert;
import java.util.List;

@Mapper
public interface UploadPartMapper extends BaseMapper<UploadPart> {
    // Lock the parent in the same statement as the insert, including on cache hits.
    @Insert("""
            <script>
            INSERT INTO upload_part
                (task_id, part_number, part_size, checksum, status, lease_id, lease_until, created_at, updated_at)
            SELECT id, #{part.partNumber}, #{part.partSize}, #{part.checksum}, #{part.status},
                   #{part.leaseId}, #{part.leaseUntil}, #{part.createdAt}, #{part.updatedAt}
            FROM upload_session
            WHERE id=#{part.taskId} AND upload_id=#{uploadId}
              AND status IN (#{pending},#{active}) AND expires_at &gt; #{part.createdAt}
            <if test="_databaseId != 'sqlite'">FOR UPDATE</if>
            </script>
            """)
    int reserve(String uploadId, UploadPart part, UploadStatus pending, UploadStatus active);

    @Select("SELECT part_number FROM upload_part WHERE task_id=#{taskId} AND status=#{status} ORDER BY part_number")
    List<Integer> numbers(long taskId, PartStatus status);
}
