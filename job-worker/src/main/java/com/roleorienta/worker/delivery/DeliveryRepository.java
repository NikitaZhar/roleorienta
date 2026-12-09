package com.roleorienta.worker.delivery;

import com.roleorienta.worker.lock.PostgresLeaderLock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Проходы и накопленные списки (JDBC; технический документ §7).
 */
@Repository
public class DeliveryRepository {

    /**
     * Порция: все подходящие вакансии, которых ещё нет в накопленном списке версии условий, в порядке потока (дата
     * первого обнаружения, затем id). Лимита нет (решение владельца 2026-10-15, стенограмма §120): после новых
     * условий видны сразу все подходящие вакансии, новые добавляются следующими проходами. Позиция: вакансия подходит
     * хотя бы к одной позиции или группе ISCO-08 версии условий (§126, §204; представление
     * {@code search_condition_match}, V77). Страна (решения
     * владельца 2026-10-20, §148): среди определённых стран вакансии есть страна пользователя или страна не определена
     * (стран нет — включается с пометкой); только «*» (удалённо «весь мир») — не выдаётся; страны не рассчитаны
     * ({@code NULL}) — не выдаётся. Логика та же, что {@code Fit.country}. Формат не подходит, если он задан в
     * условиях, указан у вакансии без противоречия и отличается; гибрид подходит к любому формату условий (решение
     * владельца 2026-10-16, §125). Логика та же, что {@code Fit.format}. Вакансии со статусом пользователя, кроме
     * «Просмотрена», — «Не интересно» и «Мои отклики» — не выдаются (§156). Совпадения с позициями ({@code m}) —
     * один раз в начале запроса, как в job-api {@code VacancyRepository.MATCHES} (§320): подзапрос к представлению
     * внутри {@code JOIN} пересчитывал его для каждой вакансии — 230–350 с на порцию, вариант — 23 мс (§324, замер
     * {@code target/s324-variant.txt}). {@code MATERIALIZED} — PostgreSQL вычисляет подзапрос один раз и не встраивает
     * его в основной: https://www.postgresql.org/docs/current/queries-with.html#QUERIES-WITH-CTE-MATERIALIZATION
     * Параметры: версия условий, проход, момент выдачи, версия условий, срок подтверждения.
     */
    private static final String PORTION = """
            WITH m AS MATERIALIZED (SELECT sm.vacancy_id FROM search_condition_match sm
                                    WHERE sm.search_condition_id = ?)
            INSERT INTO delivered_vacancy (search_condition_id, vacancy_id, pass_run_id, delivered_at)
            SELECT c.id, v.id, ?, ?
            FROM search_condition c
            JOIN vacancy v ON v.id IN (SELECT m.vacancy_id FROM m)
            WHERE c.id = ?
              AND v.state <> 'CLOSED'
              AND v.last_confirmed_at >= ?
              AND (v.work_countries && c.countries OR cardinality(v.work_countries) = 0)
              AND (c.work_format IS NULL OR v.work_format IS NULL
                   OR v.work_format IN ('CONFLICT', 'HYBRID', c.work_format))
              AND NOT EXISTS (SELECT 1 FROM vacancy_user_status st
                              WHERE st.user_id = c.user_id AND st.vacancy_id = v.id AND st.status <> 'VIEWED')
              AND NOT EXISTS (SELECT 1 FROM delivered_vacancy d
                              WHERE d.search_condition_id = c.id AND d.vacancy_id = v.id)
            ORDER BY v.first_seen_at, v.id
            ON CONFLICT DO NOTHING
            """;

    private final JdbcTemplate jdbcTemplate;

    /**
     * @param jdbcTemplate доступ к БД
     */
    public DeliveryRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * Проход окна: создаётся, если его ещё нет.
     *
     * @param windowStart начало окна расписания
     * @return id прохода
     */
    public long passRun(Instant windowStart) {
        OffsetDateTime window = utc(windowStart);
        jdbcTemplate.update("INSERT INTO pass_run (window_start) VALUES (?) ON CONFLICT (window_start) DO NOTHING",
                window);
        return jdbcTemplate.queryForObject("SELECT id FROM pass_run WHERE window_start = ?", Long.class, window);
    }

    /**
     * @return активные версии условий
     */
    public List<Long> activeConditionIds() {
        return jdbcTemplate.queryForList("SELECT id FROM search_condition WHERE active ORDER BY id", Long.class);
    }

    /**
     * Выдаёт порцию версии условий по проходу одной транзакцией. Строка условий блокируется
     * ({@code FOR UPDATE}; смена условий берёт ту же блокировку); версия не активна — ничего; порция
     * этого прохода уже выдана (повтор задания) — ничего.
     *
     * @param conditionId  версия условий
     * @param passRunId    проход
     * @param now          момент выдачи
     * @param visibleSince не подтверждённые с этого момента вакансии не выдаются
     * @return число выданных вакансий
     */
    @Transactional
    public int deliverPortion(long conditionId, long passRunId, Instant now, Instant visibleSince) {
        // выдача ссылается на вакансии — не одновременно со склейкой, которая их удаляет (§271)
        jdbcTemplate.queryForObject(PostgresLeaderLock.VACANCY_WRITE_SHARED, Integer.class);
        List<Map<String, Object>> condition = jdbcTemplate.queryForList(
                "SELECT active FROM search_condition WHERE id = ? FOR UPDATE", conditionId);
        if (condition.isEmpty() || !Boolean.TRUE.equals(condition.get(0).get("active"))) {
            return 0;
        }
        Boolean delivered = jdbcTemplate.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM delivered_vacancy WHERE search_condition_id = ? AND pass_run_id = ?)
                """, Boolean.class, conditionId, passRunId);
        if (Boolean.TRUE.equals(delivered)) {
            return 0;
        }
        return jdbcTemplate.update(PORTION, conditionId, passRunId, utc(now), conditionId, utc(visibleSince));
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
