package io.restfs.auth;

import org.apache.ibatis.annotations.*;

import java.util.List;

// app_space has a composite key, so single-ID CRUD would be unsafe.
@Mapper
public interface AppSpaceMapper {
    @Select("SELECT app_id, storage_id, bucket_name, space_code FROM app_space WHERE app_id=#{appId} ORDER BY CASE WHEN space_code='default' THEN 0 ELSE 1 END, space_code")
    List<AppSpace> locations(String appId);

    @Select("SELECT app_id, storage_id, bucket_name, space_code FROM app_space ORDER BY CASE WHEN space_code='default' THEN 0 ELSE 1 END, space_code")
    List<AppSpace> listForConsole();

    @Delete("DELETE FROM app_space WHERE app_id=#{appId}")
    int deleteForApp(String appId);

    @Insert("""
            INSERT INTO app_space(app_id,storage_id,bucket_name,space_code)
            VALUES (#{appId},#{storageId},#{bucketName},#{spaceCode})
            """)
    int insert(AppSpace location);
}
