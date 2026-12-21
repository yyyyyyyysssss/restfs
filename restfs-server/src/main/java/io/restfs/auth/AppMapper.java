package io.restfs.auth;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface AppMapper extends BaseMapper<App> {
    @Select("""
            SELECT app_id, app_name, status, permissions, default_visibility, max_size
            FROM app ORDER BY created_at, app_id
            """)
    List<App> listForConsole();
}
