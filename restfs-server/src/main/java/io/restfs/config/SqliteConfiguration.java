package io.restfs.config;

import com.baomidou.mybatisplus.autoconfigure.ConfigurationCustomizer;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.mybatis.spring.MyBatisExceptionTranslator;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.support.SQLExceptionSubclassTranslator;
import org.sqlite.SQLiteException;

import java.sql.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "restfs.db.type", havingValue = "sqlite")
class SqliteConfiguration {
    @Bean
    ConfigurationCustomizer sqliteMappings() {
        return configuration -> {
            configuration.setDatabaseId("sqlite");
            configuration.getTypeHandlerRegistry().register(LocalDateTime.class, new DateTimes());
        };
    }

    // Preserve the same idempotency and duplicate-part paths as MySQL.
    @Bean
    SqlSessionTemplate sqliteSession(SqlSessionFactory factory) {
        var fallback = new SQLExceptionSubclassTranslator();
        var translator = new MyBatisExceptionTranslator(() -> (task, sql, ex) -> {
            if (ex instanceof SQLiteException sqlite) {
                switch (sqlite.getResultCode()) {
                    case SQLITE_CONSTRAINT_UNIQUE, SQLITE_CONSTRAINT_PRIMARYKEY:
                        return new DuplicateKeyException("Duplicate RestFS key", ex);
                    default: break;
                }
            }
            return fallback.translate(task, sql, ex);
        }, false);
        return new SqlSessionTemplate(factory, factory.getConfiguration().getDefaultExecutorType(), translator);
    }

    // Fixed-width UTC text keeps lease comparisons and range indexes chronological.
    private static final class DateTimes extends BaseTypeHandler<LocalDateTime> {
        private static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS", java.util.Locale.ROOT);

        @Override public void setNonNullParameter(PreparedStatement ps, int i, LocalDateTime value, JdbcType type)
                throws SQLException {
            ps.setString(i, FORMAT.format(value));
        }

        private LocalDateTime parse(String value) {
            return value == null ? null : LocalDateTime.parse(value, FORMAT);
        }

        @Override public LocalDateTime getNullableResult(ResultSet rs, String name) throws SQLException {
            return parse(rs.getString(name));
        }
        @Override public LocalDateTime getNullableResult(ResultSet rs, int i) throws SQLException {
            return parse(rs.getString(i));
        }
        @Override public LocalDateTime getNullableResult(CallableStatement cs, int i) throws SQLException {
            return parse(cs.getString(i));
        }
    }
}
