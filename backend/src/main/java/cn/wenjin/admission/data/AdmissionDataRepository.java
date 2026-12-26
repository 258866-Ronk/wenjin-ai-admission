package cn.wenjin.admission.data;

import cn.wenjin.admission.common.Jsons;
import cn.wenjin.admission.domain.Domain.AdmissionRecord;
import cn.wenjin.admission.domain.Domain.Source;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public class AdmissionDataRepository {
    private final JdbcClient jdbc;

    public AdmissionDataRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<AdmissionRecord> findCandidates(String province, int year, String subjectType, String batch) {
        return queryCandidates(province, year, subjectType, batch);
    }

    /**
     * 优先使用考生年份数据；当该年份只有控制线、没有院校/专业录取记录时，
     * 回退到同省同科类且批次兼容的最近历史年份，绝不使用未来年份冒充当前数据。
     */
    public CandidateSet resolveCandidates(String province, int requestedYear, String subjectType, String batch) {
        List<AdmissionRecord> exact = queryCandidates(province, requestedYear, subjectType, batch);
        if (!exact.isEmpty()) return new CandidateSet(requestedYear, requestedYear, exact, false);

        Optional<Integer> fallbackYear = jdbc.sql("""
                select max(admission_year) from admission_records
                where province = :province and admission_year < :year
                  and (subject_type = :subjectType or subject_type = '综合' or subject_type is null)
                  and data_type in ('major-admission','institution-admission','MAJOR_ADMISSION','INSTITUTION_ADMISSION')
                  and (formal_score_scope is null or formal_score_scope not like '%special-path%')
                  and (formal_score_scope is null or formal_score_scope not like '%control-line%')
                  and (:batch = '' or batch = :batch or batch like concat('%', :batch, '%') or :batch like concat('%', batch, '%')
                       or (:batch like '%本科%' and batch like '%本科%') or (:batch like '%专科%' and batch like '%专科%'))
                """)
                .param("province", province)
                .param("year", requestedYear)
                .param("subjectType", subjectType == null ? "" : subjectType)
                .param("batch", batch == null ? "" : batch)
                .query(Integer.class)
                .optional();
        if (fallbackYear.isEmpty()) return new CandidateSet(requestedYear, requestedYear, List.of(), false);

        int dataYear = fallbackYear.get();
        return new CandidateSet(requestedYear, dataYear,
                queryCandidates(province, dataYear, subjectType, batch), true);
    }

    private List<AdmissionRecord> queryCandidates(String province, int year, String subjectType, String batch) {
        return jdbc.sql("""
                select * from admission_records
                where province = :province and admission_year = :year
                  and (subject_type = :subjectType or subject_type = '综合' or subject_type is null)
                  and data_type in ('major-admission','institution-admission','MAJOR_ADMISSION','INSTITUTION_ADMISSION')
                  and (formal_score_scope is null or formal_score_scope not like '%special-path%')
                  and (formal_score_scope is null or formal_score_scope not like '%control-line%')
                  and (:batch = '' or batch = :batch or batch like concat('%', :batch, '%') or :batch like concat('%', batch, '%')
                       or (:batch like '%本科%' and batch like '%本科%') or (:batch like '%专科%' and batch like '%专科%'))
                order by source_published_at desc, min_rank_end asc, min_score desc
                fetch first 300 rows only
                """)
                .param("province", province)
                .param("year", year)
                .param("subjectType", subjectType == null ? "" : subjectType)
                .param("batch", batch == null ? "" : batch)
                .query(this::mapAdmission)
                .list();
    }

    public List<AdmissionRecord> search(String keyword, int limit) {
        String pattern = "%" + (keyword == null ? "" : keyword.trim()) + "%";
        return jdbc.sql("""
                select * from admission_records
                where (school_name like :pattern or major_name like :pattern or city like :pattern)
                order by admission_year desc, source_published_at desc
                fetch first :limit rows only
                """)
                .param("pattern", pattern)
                .param("limit", Math.min(Math.max(limit, 1), 100))
                .query(this::mapAdmission)
                .list();
    }

    public List<String> availableRecommendationProvinces(int requestedYear, String subjectType) {
        return jdbc.sql("""
                select distinct province from admission_records
                where admission_year <= :year
                  and (subject_type = :subjectType or subject_type = '综合' or subject_type is null)
                  and data_type in ('major-admission','institution-admission','MAJOR_ADMISSION','INSTITUTION_ADMISSION')
                  and (formal_score_scope is null or formal_score_scope not like '%special-path%')
                  and (formal_score_scope is null or formal_score_scope not like '%control-line%')
                order by province
                """)
                .param("year", requestedYear)
                .param("subjectType", subjectType == null ? "" : subjectType)
                .query(String.class)
                .list();
    }

    public Optional<AdmissionRecord> findById(String id) {
        return jdbc.sql("select * from admission_records where id = :id")
                .param("id", id).query(this::mapAdmission).optional();
    }

    public Optional<Source> findSource(String id) {
        return jdbc.sql("select * from data_sources where id = :id")
                .param("id", id)
                .query((rs, rowNum) -> new Source(rs.getString("id"), rs.getString("name"),
                        rs.getString("publisher"), rs.getString("source_url"),
                        rs.getString("source_quality"), instant(rs, "source_published_at"),
                        instant(rs, "retrieved_at"), rs.getString("checksum"),
                        Jsons.stringList(rs.getString("cautions_json"))))
                .optional();
    }

    public List<Source> findSources(List<String> ids) {
        if (ids == null || ids.isEmpty()) return List.of();
        return ids.stream().distinct().map(this::findSource).flatMap(Optional::stream).toList();
    }

    public Optional<Integer> scoreToRank(String province, int year, String subjectType, int score) {
        return jdbc.sql("""
                select rank_end from rank_segments
                where province = :province and admission_year = :year and subject_type = :subjectType
                order by abs(score - :score), score desc fetch first 1 row only
                """)
                .param("province", province).param("year", year)
                .param("subjectType", subjectType).param("score", score)
                .query(Integer.class).optional();
    }

    public String activeDatasetVersion(String province, int year) {
        return jdbc.sql("""
                select version_name from dataset_versions where status = 'ACTIVE'
                order by activated_at desc fetch first 1 row only
                """).query(String.class).optional().orElse("unavailable-" + province + "-" + year);
    }

    public Coverage coverage(String province, int year) {
        List<CoverageRow> rows = jdbc.sql("""
                select data_type, count(*) record_count,
                       sum(case when min_rank_end is not null then 1 else 0 end) rank_count,
                       sum(case when rank_unavailable then 1 else 0 end) unavailable_count
                from admission_records where province = :province and admission_year = :year
                group by data_type order by data_type
                """)
                .param("province", province).param("year", year)
                .query((rs, rowNum) -> new CoverageRow(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)))
                .list();
        return new Coverage(province, year, rows, rows.stream().mapToLong(CoverageRow::recordCount).sum());
    }

    private AdmissionRecord mapAdmission(ResultSet rs, int rowNum) throws SQLException {
        return new AdmissionRecord(rs.getString("id"), rs.getString("business_key"),
                rs.getString("dataset_version"), rs.getString("province"), rs.getInt("admission_year"),
                rs.getString("subject_type"), rs.getString("batch"), rs.getString("school_name"),
                rs.getString("school_code"), Jsons.stringList(rs.getString("school_tags_json")),
                rs.getString("city"), rs.getString("data_type"), rs.getString("major_name"),
                rs.getString("major_code"), rs.getString("major_group"), rs.getString("elective_requirement"),
                Jsons.stringList(rs.getString("required_subjects_json")),
                Jsons.stringList(rs.getString("any_subjects_json")), nullableInt(rs, "min_score"),
                rs.getBigDecimal("avg_score"), nullableInt(rs, "max_score"),
                nullableInt(rs, "min_rank_start"), nullableInt(rs, "min_rank_end"),
                nullableInt(rs, "plan_count"), nullableInt(rs, "tuition"),
                rs.getString("formal_score_scope"), rs.getBoolean("rank_unavailable"),
                rs.getBoolean("score_only"), rs.getString("admission_type"),
                rs.getString("admission_subtype"), Jsons.stringList(rs.getString("medical_restrictions_json")),
                rs.getString("source_id"), rs.getString("source_url"), rs.getString("source_quality"),
                instant(rs, "source_published_at"), Jsons.stringList(rs.getString("cautions_json")));
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        var value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    public record Coverage(String province, int year, List<CoverageRow> rows, long totalRecords) {
    }

    public record CoverageRow(String dataType, long recordCount, long rankCount, long unavailableCount) {
    }

    public record CandidateSet(int requestedYear, int dataYear, List<AdmissionRecord> records,
                               boolean historicalFallback) {
    }
}
