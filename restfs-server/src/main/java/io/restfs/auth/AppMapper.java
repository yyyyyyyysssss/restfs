package io.restfs.auth;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.Delete;

import java.util.List;

@Mapper
public interface AppMapper extends BaseMapper<App> {
    @lombok.Getter
    @lombok.Setter
    class ConsoleRow extends App {
        private boolean independent;
        private boolean passwordSet;
    }

    @Select("""
            SELECT a.app_id, a.app_name, a.status, a.permissions, a.default_visibility, a.max_size, a.webdav_mode,
                   (p.app_id IS NOT NULL) AS independent, (p.password_hash IS NOT NULL) AS password_set
            FROM app a LEFT JOIN app_webdav_password p ON a.app_id=p.app_id ORDER BY a.created_at, a.app_id
            """)
    List<ConsoleRow> listForConsole();

    // No row means AppSecret, including for installations predating independent passwords.
    @Select("SELECT COALESCE(password_hash, '') FROM app_webdav_password WHERE app_id=#{id}")
    String davHash(String id);

    @Insert("INSERT INTO app_webdav_password(app_id, password_hash) VALUES (#{id}, #{hash})")
    void insertDavPassword(String id, String hash);

    @Update("UPDATE app_webdav_password SET password_hash=#{hash} WHERE app_id=#{id}")
    int replaceDavPassword(String id, String hash);

    @Delete("DELETE FROM app_webdav_password WHERE app_id=#{id}")
    void removeDavPassword(String id);
}
