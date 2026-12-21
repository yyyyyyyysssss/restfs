package io.restfs.auth;

import org.apache.ibatis.annotations.*;

import java.util.List;

// app_storage has a composite key, so single-ID CRUD would be unsafe.
@Mapper
public interface AppStorageMapper {
    @Select("SELECT app_id, storage_id, bucket_name, display_name, sort_order FROM app_storage WHERE app_id=#{appId} ORDER BY sort_order")
    List<AppStorage> locations(String appId);

    @Select("SELECT app_id, storage_id, bucket_name, display_name, sort_order FROM app_storage ORDER BY sort_order")
    List<AppStorage> listForConsole();

    @Delete("DELETE FROM app_storage WHERE app_id=#{appId}")
    int deleteForApp(String appId);

    @Insert("""
            INSERT INTO app_storage(app_id,storage_id,bucket_name,display_name,sort_order)
            VALUES (#{appId},#{storageId},#{bucketName},#{displayName},#{sortOrder})
            """)
    int insert(AppStorage location);
}
