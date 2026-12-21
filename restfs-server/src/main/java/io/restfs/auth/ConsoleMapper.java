package io.restfs.auth;

import org.apache.ibatis.annotations.Mapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Mapper
public interface ConsoleMapper {
    record Search(boolean tasks, boolean ascending, Long cursor, Map<String, String> filters,
                  String query, String prefix) {}

    List<Map<String, Object>> page(Search search);
    Optional<Map<String, Object>> detail(String id);
    String findFile(String appId, String checksum, long size, String bucket, String storageId);
    List<Map<String, Object>> groups(LocalDateTime since);
    List<Map<String, Object>> daily(LocalDateTime since);
    List<Map<String, Object>> kinds();
}
