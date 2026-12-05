package com.comprehensive.eureka.chatbot.benchmark;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 채팅 이력 페이지 조회 성능 측정. 기본 테스트에서는 제외되며
 * ./gradlew benchmarkTest --tests '*ChatHistoryQueryBenchmark' 로 실행한다.
 * 결과는 build/reports/benchmark/chat-history.md 에 기록된다.
 *
 * 같은 데이터(100만 건)에서 변경 전 쿼리를 먼저 측정하고, 복합 인덱스를 추가한 뒤 변경 후 쿼리를 측정한다.
 * 변경 전에도 JPA가 외래 키로 만드는 chat_room_id 인덱스는 있는 상태로 측정한다.
 */
@Tag("benchmark")
class ChatHistoryQueryBenchmark {

    private static final int TOTAL_ROWS = 1_000_000;
    private static final int PAGE_SIZE = 50;
    private static final int WARMUP = 5;
    private static final int ITERATIONS = 30;
    private static final long BASE_TIMESTAMP = 1_700_000_000_000L;

    private static final String SELECT = "SELECT id, user_id, chat_room_id, message, is_bot, timestamp, "
            + "is_recommend, is_plan_show, recommend_reason FROM chat_message WHERE chat_room_id = ? AND user_id = ? ";
    private static final String BEFORE_RECENT = SELECT + "ORDER BY timestamp DESC LIMIT " + PAGE_SIZE;
    private static final String BEFORE_PRIOR = SELECT + "AND id < ? ORDER BY timestamp DESC LIMIT " + PAGE_SIZE;
    private static final String AFTER_RECENT = SELECT + "ORDER BY timestamp DESC, id DESC LIMIT " + PAGE_SIZE;
    private static final String AFTER_PRIOR = SELECT
            + "AND (timestamp < ? OR (timestamp = ? AND id < ?)) ORDER BY timestamp DESC, id DESC LIMIT " + PAGE_SIZE;

    private static final String HANDLER_READS = "SELECT COALESCE(SUM(VARIABLE_VALUE), 0) FROM performance_schema.session_status "
            + "WHERE VARIABLE_NAME IN ('Handler_read_first', 'Handler_read_key', 'Handler_read_last', "
            + "'Handler_read_next', 'Handler_read_prev', 'Handler_read_rnd', 'Handler_read_rnd_next')";

    /**
     * 일반 채팅방: 채팅방 900개 × 메시지 1,000건 (451번 방, 사용자 51)
     * 대형 채팅방: 채팅방 1개 × 메시지 100,000건 (1번 방, 사용자 1)
     * timestamp는 2건씩 같은 값을 가진다. 이전 페이지 커서는 각 채팅방의 중간 메시지다.
     */
    private static List<Scenario> scenarios() {
        long normalCursorId = 549_501;
        long normalCursorTimestamp = BASE_TIMESTAMP + 250;
        long heavyCursorId = 50_001;
        long heavyCursorTimestamp = BASE_TIMESTAMP + 25_000;
        return List.of(
                new Scenario("일반 채팅방(1,000건), 최근 페이지",
                        BEFORE_RECENT, new long[]{451, 51}, AFTER_RECENT, new long[]{451, 51}),
                new Scenario("일반 채팅방(1,000건), 이전 페이지",
                        BEFORE_PRIOR, new long[]{451, 51, normalCursorId},
                        AFTER_PRIOR, new long[]{451, 51, normalCursorTimestamp, normalCursorTimestamp, normalCursorId}),
                new Scenario("대형 채팅방(100,000건), 최근 페이지",
                        BEFORE_RECENT, new long[]{1, 1}, AFTER_RECENT, new long[]{1, 1}),
                new Scenario("대형 채팅방(100,000건), 이전 페이지",
                        BEFORE_PRIOR, new long[]{1, 1, heavyCursorId},
                        AFTER_PRIOR, new long[]{1, 1, heavyCursorTimestamp, heavyCursorTimestamp, heavyCursorId})
        );
    }

    @Test
    void 채팅_이력_페이지_조회_인덱스_적용_전후() throws Exception {
        try (MySQLContainer<?> mysql = new MySQLContainer<>(DockerImageName.parse("mysql:8.4"))) {
            mysql.start();
            // 읽은 행 수를 재기 위해 FLUSH STATUS 권한이 있는 root로 접속
            try (Connection connection = DriverManager.getConnection(mysql.getJdbcUrl(), "root", mysql.getPassword())) {
                createSchema(connection);
                seed(connection);

                List<Scenario> scenarios = scenarios();
                List<Result> before = new ArrayList<>();
                for (Scenario scenario : scenarios) {
                    before.add(measure(connection, scenario.beforeSql(), scenario.beforeParams()));
                }

                execute(connection, "CREATE INDEX idx_chat_message_room_user_timestamp_id "
                        + "ON chat_message (chat_room_id, user_id, timestamp, id)");
                execute(connection, "ANALYZE TABLE chat_message");

                List<Result> after = new ArrayList<>();
                for (Scenario scenario : scenarios) {
                    after.add(measure(connection, scenario.afterSql(), scenario.afterParams()));
                }

                writeReport(scenarios, before, after);
            }
        }
    }

    private static void createSchema(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE chat_message (
                    id BIGINT NOT NULL,
                    user_id BIGINT,
                    chat_room_id BIGINT,
                    message LONGTEXT,
                    is_bot BIT NOT NULL,
                    timestamp BIGINT,
                    is_recommend BIT NOT NULL,
                    is_plan_show BIT NOT NULL,
                    recommend_reason VARCHAR(255),
                    PRIMARY KEY (id),
                    KEY fk_chat_message_chat_room (chat_room_id)
                ) ENGINE = InnoDB
                """);
        execute(connection, "CREATE TABLE digit (d TINYINT NOT NULL PRIMARY KEY)");
        execute(connection, "INSERT INTO digit (d) VALUES (0), (1), (2), (3), (4), (5), (6), (7), (8), (9)");
    }

    private static void seed(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            int inserted = statement.executeUpdate("""
                    INSERT INTO chat_message
                        (id, user_id, chat_room_id, message, is_bot, timestamp, is_recommend, is_plan_show, recommend_reason)
                    SELECT n + 1,
                           CASE WHEN n < 100000 THEN 1 ELSE 2 + MOD(FLOOR((n - 100000) / 1000), 100) END,
                           CASE WHEN n < 100000 THEN 1 ELSE 2 + FLOOR((n - 100000) / 1000) END,
                           REPEAT('x', 64),
                           MOD(n, 2),
                           1700000000000 + CASE WHEN n < 100000 THEN FLOOR(n / 2) ELSE FLOOR(MOD(n - 100000, 1000) / 2) END,
                           0, 0, NULL
                    FROM (SELECT d0.d + 10 * d1.d + 100 * d2.d + 1000 * d3.d + 10000 * d4.d + 100000 * d5.d AS n
                          FROM digit d0, digit d1, digit d2, digit d3, digit d4, digit d5) numbers
                    ORDER BY n
                    """);
            assertThat(inserted).isEqualTo(TOTAL_ROWS);
        }
        execute(connection, "ANALYZE TABLE chat_message");
    }

    private static Result measure(Connection connection, String sql, long[] params) throws SQLException {
        for (int i = 0; i < WARMUP; i++) {
            assertThat(run(connection, sql, params)).isEqualTo(PAGE_SIZE);
        }
        double[] millis = new double[ITERATIONS];
        for (int i = 0; i < ITERATIONS; i++) {
            long start = System.nanoTime();
            assertThat(run(connection, sql, params)).isEqualTo(PAGE_SIZE);
            millis[i] = (System.nanoTime() - start) / 1_000_000.0;
        }
        Arrays.sort(millis);
        double average = Arrays.stream(millis).average().orElse(0);
        return new Result(average, pct(millis, 50), pct(millis, 95),
                rowsRead(connection, sql, params), explain(connection, sql, params));
    }

    private static int run(Connection connection, String sql, long[] params) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                statement.setLong(i + 1, params[i]);
            }
            int rows = 0;
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    resultSet.getString("message");
                    rows++;
                }
            }
            return rows;
        }
    }

    /** 쿼리 1회 실행 동안 InnoDB에서 읽은 행 수 (Handler_read_* 합계, 상태 조회 자체의 증가분은 뺀다). */
    private static long rowsRead(Connection connection, String sql, long[] params) throws SQLException {
        execute(connection, "FLUSH STATUS");
        long overhead = handlerReads(connection);
        execute(connection, "FLUSH STATUS");
        run(connection, sql, params);
        return handlerReads(connection) - overhead;
    }

    private static long handlerReads(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(HANDLER_READS)) {
            resultSet.next();
            return resultSet.getLong(1);
        }
    }

    private static String explain(Connection connection, String sql, long[] params) throws SQLException {
        String literal = sql;
        for (long param : params) {
            literal = literal.replaceFirst("\\?", Long.toString(param));
        }
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("EXPLAIN FORMAT=TREE " + literal)) {
            resultSet.next();
            return resultSet.getString(1);
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static double pct(double[] sorted, int p) {
        return sorted[Math.min(sorted.length - 1, (int) Math.ceil(p / 100.0 * sorted.length) - 1)];
    }

    private static void writeReport(List<Scenario> scenarios, List<Result> before, List<Result> after) throws Exception {
        List<String> report = new ArrayList<>();
        report.add("# 채팅 이력 페이지 조회 성능 측정");
        report.add("");
        report.add("- MySQL 8.4 (Testcontainers, 로컬), 메시지 " + String.format("%,d", TOTAL_ROWS) + "건, 페이지 크기 " + PAGE_SIZE);
        report.add("- 워밍업 " + WARMUP + "회 후 " + ITERATIONS + "회 측정, 단위 ms, 단일 연결에서 순차 실행");
        report.add("- 변경 전: chat_room_id 외래 키 인덱스만 있음 / 변경 후: (chat_room_id, user_id, timestamp, id) 인덱스 추가");
        report.add("");
        report.add("| 시나리오 | 구분 | 평균 | p50 | p95 | 읽은 행 수 | filesort |");
        report.add("| --- | --- | ---: | ---: | ---: | ---: | --- |");
        for (int i = 0; i < scenarios.size(); i++) {
            report.add(row(scenarios.get(i).name(), "변경 전", before.get(i)));
            report.add(row(scenarios.get(i).name(), "변경 후", after.get(i)));
        }
        report.add("");
        report.add("## 실행 계획 (EXPLAIN FORMAT=TREE)");
        for (int i = 0; i < scenarios.size(); i++) {
            report.add("");
            report.add("### " + scenarios.get(i).name());
            report.add("");
            report.add("변경 전");
            report.add("```");
            report.add(before.get(i).plan());
            report.add("```");
            report.add("변경 후");
            report.add("```");
            report.add(after.get(i).plan());
            report.add("```");
        }
        Path out = Path.of("build/reports/benchmark/chat-history.md");
        Files.createDirectories(out.getParent());
        Files.write(out, report);
    }

    private static String row(String name, String label, Result result) {
        return String.format("| %s | %s | %.3f | %.3f | %.3f | %,d | %s |", name, label,
                result.average(), result.p50(), result.p95(), result.rowsRead(),
                result.plan().contains("Sort") ? "있음" : "없음");
    }

    private record Scenario(String name, String beforeSql, long[] beforeParams, String afterSql, long[] afterParams) {
    }

    private record Result(double average, double p50, double p95, long rowsRead, String plan) {
    }
}
