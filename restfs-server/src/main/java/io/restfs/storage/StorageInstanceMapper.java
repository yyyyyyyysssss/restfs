package io.restfs.storage;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.*;

import java.util.Set;

@Mapper
public interface StorageInstanceMapper extends BaseMapper<StorageInstance> {
    @Update("""
            UPDATE storage_instance SET name=#{name}, config_ciphertext=#{ciphertext}, version=version+1
            WHERE storage_id=#{id} AND version=#{version}
            """)
    int configure(String id, long version, String name, String ciphertext);

    @Update("UPDATE storage_instance SET is_default=false WHERE is_default=true")
    int clearDefault();

    @Update("UPDATE storage_instance SET is_default=true WHERE storage_id=#{id} AND enabled=true AND version=#{version}")
    int setDefault(String id, long version);

    @Update("UPDATE storage_instance SET enabled=#{enabled}, version=version+1 WHERE storage_id=#{id} AND version=#{version}")
    int setEnabled(String id, long version, boolean enabled);

    @Delete("DELETE FROM storage_instance WHERE storage_id=#{id} AND version=#{version}")
    int deleteVersion(String id, long version);

    String referencedBucket(@Param("id") String id, @Param("buckets") Set<String> buckets);
}
