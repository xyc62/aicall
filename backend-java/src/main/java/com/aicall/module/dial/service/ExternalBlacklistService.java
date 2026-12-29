package com.aicall.module.dial.service;

import com.aicall.common.BizException;
import com.aicall.config.ExternalBlacklistProperties;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 从库（firsttime）黑名单查询。
 * <p>
 * 独立数据源由本类内部懒加载管理，<b>不</b>注册为 Spring Bean，避免影响主库
 * {@code DataSourceAutoConfiguration}、MyBatis-Plus 与 Flyway。
 */
@Service
public class ExternalBlacklistService {
    private static final Logger log = LoggerFactory.getLogger(ExternalBlacklistService.class);
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String QUERY_SQL =
            "SELECT sid, number, type, createTime FROM blacklist "
                    + "WHERE number IN (:numbers) ORDER BY createTime DESC, sid DESC";

    public record ExternalBlacklistHit(String sid, String number, String type, String createTime) {}

    private final ExternalBlacklistProperties props;
    private volatile HikariDataSource dataSource;
    private volatile NamedParameterJdbcTemplate jdbcTemplate;

    public ExternalBlacklistService(ExternalBlacklistProperties props) {
        this.props = props;
    }

    @PreDestroy
    public void close() {
        HikariDataSource ds = dataSource;
        dataSource = null;
        jdbcTemplate = null;
        if (ds == null) return;
        try {
            ds.close();
        } catch (Exception e) {
            log.warn("External blacklist datasource close failed: {}", e.toString());
        }
    }

    /**
     * 批量查询从库黑名单。返回 {@code 原始phone -> 最新一条命中记录}；号码带不带 {@code +86} 均可命中。
     * 查询失败时按 {@code fail-open} 决定：放行（返回已命中结果）或抛出 503。
     */
    public Map<String, ExternalBlacklistHit> findBlacklisted(Collection<String> phones) {
        String url = props.getUrl();
        if (!props.isEnabled() || url == null || url.isBlank() || phones == null || phones.isEmpty()) {
            return Map.of();
        }

        // queryKey -> 该键对应的全部原始 phone
        Map<String, Set<String>> originalByQueryKey = new HashMap<>();
        for (String phone : phones) {
            String key = normalize(phone);
            if (key != null) {
                originalByQueryKey.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(phone);
            }
        }
        if (originalByQueryKey.isEmpty()) {
            return Map.of();
        }

        Map<String, ExternalBlacklistHit> hits = new HashMap<>();
        try {
            NamedParameterJdbcTemplate jdbc = template();
            List<String> keys = List.copyOf(originalByQueryKey.keySet());
            int batchSize = Math.max(1, props.getBatchSize());
            for (int from = 0; from < keys.size(); from += batchSize) {
                List<String> chunk = keys.subList(from, Math.min(keys.size(), from + batchSize));
                List<ExternalBlacklistHit> rows = jdbc.query(QUERY_SQL,
                        new MapSqlParameterSource("numbers", chunk),
                        (rs, i) -> mapRow(rs));
                // 结果已按 createTime DESC, sid DESC 排序：同一 number 首次出现即最新记录
                for (ExternalBlacklistHit row : rows) {
                    Set<String> originals = originalByQueryKey.get(row.number());
                    if (originals == null) continue;
                    for (String original : originals) {
                        hits.putIfAbsent(original, row);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("External blacklist query failed ({} numbers, failOpen={}): {}", originalByQueryKey.size(),
                    props.isFailOpen(), e.toString());
            if (!props.isFailOpen()) {
                throw new BizException(503, "从库黑名单查询失败，请稍后重试");
            }
        }
        return hits;
    }

    private NamedParameterJdbcTemplate template() {
        NamedParameterJdbcTemplate t = jdbcTemplate;
        if (t != null) return t;
        synchronized (this) {
            if (jdbcTemplate == null) {
                HikariConfig cfg = new HikariConfig();
                cfg.setJdbcUrl(props.getUrl());
                if (props.getDriverClassName() != null && !props.getDriverClassName().isBlank()) {
                    cfg.setDriverClassName(props.getDriverClassName());
                }
                cfg.setUsername(props.getUsername());
                cfg.setPassword(props.getPassword());
                cfg.setMaximumPoolSize(5);
                cfg.setMinimumIdle(1);
                cfg.setConnectionTimeout(props.getConnectionTimeoutMs());
                // 不在启动时试连：从库不可达不应阻止初始化，错误留到首次查询暴露
                cfg.setInitializationFailTimeout(-1);
                cfg.setReadOnly(true);
                cfg.setPoolName("ext-blacklist-hikari");
                dataSource = new HikariDataSource(cfg);
                jdbcTemplate = new NamedParameterJdbcTemplate(dataSource);
            }
            return jdbcTemplate;
        }
    }

    /** 去空白、去前导 +86；仅纯数字（5–20 位）视为有效查询键，否则返回 null。 */
    static String normalize(String phone) {
        if (phone == null) return null;
        String s = phone.replaceAll("\\s+", "");
        if (s.startsWith("+86")) s = s.substring(3);
        if (s.isEmpty() || s.length() > 20) return null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return null;
        }
        return s.length() >= 5 ? s : null;
    }

    private static ExternalBlacklistHit mapRow(ResultSet rs) throws SQLException {
        long sid = rs.getLong("sid");
        boolean sidNull = rs.wasNull();
        Timestamp ts = rs.getTimestamp("createTime");
        return new ExternalBlacklistHit(
                sidNull ? null : String.valueOf(sid),
                rs.getString("number"),
                rs.getString("type"),
                ts == null ? null : ts.toLocalDateTime().format(TS_FMT)
        );
    }
}
