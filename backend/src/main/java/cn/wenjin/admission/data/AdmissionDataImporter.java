package cn.wenjin.admission.data;

import cn.wenjin.admission.common.Ids;
import cn.wenjin.admission.common.Jsons;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.io.InputStream;
import java.math.BigDecimal;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

@Service
public class AdmissionDataImporter {
    private final NamedParameterJdbcTemplate jdbc;

    public AdmissionDataImporter(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public ImportResult importResource(Resource resource, ImportOptions options) {
        try (InputStream input = resource.getInputStream()) {
            JsonNode root = Jsons.mapper().readTree(input);
            String dataset = text(root, "dataset").orElse(options.datasetVersion());
            Stats stats = new Stats();
            if (!options.dryRun()) importDeclaredSources(root, stats);
            for (JsonNode record : recordNodes(root)) {
                stats.read++;
                try {
                    if (!matches(record, options)) {
                        stats.skipped++;
                        continue;
                    }
                    String dataType = normalizedDataType(text(record, "dataType").orElse("UNKNOWN"));
                    if (dataType.equals("RANK_SEGMENT")) importRank(record, dataset, options, stats);
                    else importAdmission(record, dataset, options, stats);
                } catch (Exception exception) {
                    stats.failures.add(new Failure(stats.read - 1, exception.getMessage(), truncate(record.toString(), 800)));
                }
            }
            return stats.result(dataset);
        } catch (Exception exception) {
            throw new IllegalArgumentException("Cannot import " + resource.getDescription(), exception);
        }
    }

    private void importDeclaredSources(JsonNode root, Stats stats) {
        JsonNode sources = root.get("sourceNotes");
        if (sources == null || !sources.isArray()) return;
        for (JsonNode source : sources) upsertSource(source, null, stats);
    }

    private List<JsonNode> recordNodes(JsonNode root) {
        List<JsonNode> rows = new ArrayList<>();
        if (root.isArray()) root.forEach(rows::add);
        for (String field : List.of("records", "rankConversions")) {
            JsonNode node = root.get(field);
            if (node != null && node.isArray()) node.forEach(rows::add);
        }
        return rows;
    }

    private boolean matches(JsonNode record, ImportOptions options) {
        String province = text(record, "province").orElse("");
        Integer year = integer(record, "year").orElse(null);
        String type = normalizedDataType(text(record, "dataType").orElse("UNKNOWN"));
        return (options.provinces().isEmpty() || options.provinces().contains(province))
                && (options.years().isEmpty() || options.years().contains(year))
                && (options.dataTypes().isEmpty() || options.dataTypes().contains(type));
    }

    private void importAdmission(JsonNode record, String dataset, ImportOptions options, Stats stats) {
        String province = requiredText(record, "province");
        int year = integer(record, "year").orElseThrow(() -> new IllegalArgumentException("year missing"));
        String dataType = normalizedDataType(requiredText(record, "dataType"));
        String sourceId = text(record, "sourceId").orElse("unknown-" + Ids.sha256(record.toString()).substring(0, 12));
        if (!options.dryRun()) upsertSource(null, record, stats);
        String businessKey = businessKey(record, dataType);
        String checksum = Ids.sha256(record.toString());
        Existing existing = findExisting("admission_records", businessKey);
        if (existing != null && existing.checksum().equals(checksum)) {
            stats.duplicates++;
            return;
        }
        if (options.dryRun()) {
            if (existing == null) stats.inserted++; else stats.updated++;
            return;
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", existing == null ? Ids.uuid() : existing.id())
                .addValue("businessKey", businessKey).addValue("dataset", dataset)
                .addValue("province", province).addValue("year", year)
                .addValue("subjectType", text(record, "subjectType").orElse(null), Types.VARCHAR)
                .addValue("batch", text(record, "batch").orElse(null), Types.VARCHAR)
                .addValue("schoolName", text(record, "schoolName").orElse(null), Types.VARCHAR)
                .addValue("schoolCode", text(record, "schoolCode").orElse(null), Types.VARCHAR)
                .addValue("schoolTags", arrayJson(record, "schoolTags"))
                .addValue("city", text(record, "city").orElse(null), Types.VARCHAR)
                .addValue("dataType", dataType)
                .addValue("majorName", text(record, "majorName").orElse(null), Types.VARCHAR)
                .addValue("majorCode", text(record, "majorCode").orElse(null), Types.VARCHAR)
                .addValue("majorGroup", text(record, "majorGroup").orElse(null), Types.VARCHAR)
                .addValue("elective", firstText(record, "electiveRequirement", "subjectRequirement").orElse(null), Types.VARCHAR)
                .addValue("requiredSubjects", subjectList(record, true))
                .addValue("anySubjects", subjectList(record, false))
                .addValue("minScore", integer(record, "minScore").orElse(null), Types.INTEGER)
                .addValue("avgScore", decimal(record, "avgScore", "averageScore").orElse(null), Types.DECIMAL)
                .addValue("maxScore", integer(record, "maxScore").orElse(null), Types.INTEGER)
                .addValue("rankStart", firstInteger(record, "minRankStart", "minRank").orElse(null), Types.INTEGER)
                .addValue("rankEnd", firstInteger(record, "minRankEnd", "minRank").orElse(null), Types.INTEGER)
                .addValue("planCount", firstInteger(record, "planCount", "admittedCount", "filingCount").orElse(null), Types.INTEGER)
                .addValue("tuition", integerFromText(record, "tuition").orElse(null), Types.INTEGER)
                .addValue("scope", text(record, "formalScoreScope").orElse(null), Types.VARCHAR)
                .addValue("rankUnavailable", bool(record, "rankUnavailable").orElse(false))
                .addValue("scoreOnly", bool(record, "scoreOnly").orElse(false))
                .addValue("admissionType", text(record, "admissionType").orElse(null), Types.VARCHAR)
                .addValue("admissionSubtype", text(record, "admissionSubtype").orElse(null), Types.VARCHAR)
                .addValue("medicalRestrictions", arrayJson(record, "medicalRestrictions"))
                .addValue("sourceId", sourceId).addValue("sourceUrl", sourceUrl(record))
                .addValue("sourceQuality", text(record, "sourceQuality").orElse("unknown-source"))
                .addValue("sourcePublishedAt", instant(record, "sourcePublishedAt").orElse(null), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("cautions", arrayJson(record, "cautions"))
                .addValue("rawJson", record.toString()).addValue("checksum", checksum)
                .addValue("now", OffsetDateTime.now(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE);
        if (existing == null) {
            jdbc.update("""
                    insert into admission_records(id,business_key,dataset_version,province,admission_year,subject_type,batch,
                    school_name,school_code,school_tags_json,city,data_type,major_name,major_code,major_group,elective_requirement,
                    required_subjects_json,any_subjects_json,min_score,avg_score,max_score,min_rank_start,min_rank_end,plan_count,tuition,
                    formal_score_scope,rank_unavailable,score_only,admission_type,admission_subtype,medical_restrictions_json,source_id,
                    source_url,source_quality,source_published_at,cautions_json,raw_json,checksum,created_at,updated_at) values
                    (:id,:businessKey,:dataset,:province,:year,:subjectType,:batch,:schoolName,:schoolCode,:schoolTags,:city,:dataType,
                    :majorName,:majorCode,:majorGroup,:elective,:requiredSubjects,:anySubjects,:minScore,:avgScore,:maxScore,:rankStart,
                    :rankEnd,:planCount,:tuition,:scope,:rankUnavailable,:scoreOnly,:admissionType,:admissionSubtype,:medicalRestrictions,
                    :sourceId,:sourceUrl,:sourceQuality,:sourcePublishedAt,:cautions,:rawJson,:checksum,:now,:now)
                    """, params);
            stats.inserted++;
        } else {
            jdbc.update("""
                    update admission_records set dataset_version=:dataset,province=:province,admission_year=:year,subject_type=:subjectType,
                    batch=:batch,school_name=:schoolName,school_code=:schoolCode,school_tags_json=:schoolTags,city=:city,data_type=:dataType,
                    major_name=:majorName,major_code=:majorCode,major_group=:majorGroup,elective_requirement=:elective,
                    required_subjects_json=:requiredSubjects,any_subjects_json=:anySubjects,min_score=:minScore,avg_score=:avgScore,
                    max_score=:maxScore,min_rank_start=:rankStart,min_rank_end=:rankEnd,plan_count=:planCount,tuition=:tuition,
                    formal_score_scope=:scope,rank_unavailable=:rankUnavailable,score_only=:scoreOnly,admission_type=:admissionType,
                    admission_subtype=:admissionSubtype,medical_restrictions_json=:medicalRestrictions,source_id=:sourceId,
                    source_url=:sourceUrl,source_quality=:sourceQuality,source_published_at=:sourcePublishedAt,cautions_json=:cautions,
                    raw_json=:rawJson,checksum=:checksum,updated_at=:now where business_key=:businessKey
                    """, params);
            stats.updated++;
        }
    }

    private void importRank(JsonNode record, String dataset, ImportOptions options, Stats stats) {
        String province = requiredText(record, "province");
        int year = integer(record, "year").orElseThrow();
        String subject = requiredText(record, "subjectType");
        int score = integer(record, "score").orElseThrow();
        String sourceId = text(record, "sourceId").orElse("rank-source-" + province + "-" + year);
        if (!options.dryRun()) upsertSource(null, record, stats);
        String businessKey = Ids.sha256(String.join("|", province, String.valueOf(year), subject, String.valueOf(score)));
        String checksum = Ids.sha256(record.toString());
        Existing existing = findExisting("rank_segments", businessKey);
        if (existing != null && existing.checksum().equals(checksum)) {
            stats.duplicates++;
            return;
        }
        if (options.dryRun()) {
            if (existing == null) stats.inserted++; else stats.updated++;
            return;
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", existing == null ? Ids.uuid() : existing.id()).addValue("businessKey", businessKey)
                .addValue("dataset", dataset).addValue("province", province).addValue("year", year)
                .addValue("subject", subject).addValue("score", score)
                .addValue("rankStart", integer(record, "rankStart").orElse(null), Types.INTEGER)
                .addValue("rankEnd", integer(record, "rankEnd").orElseThrow())
                .addValue("sameCount", integer(record, "sameRankScore").orElse(null), Types.INTEGER)
                .addValue("sourceId", sourceId).addValue("sourceUrl", sourceUrl(record))
                .addValue("checksum", checksum);
        if (existing == null) {
            jdbc.update("insert into rank_segments(id,business_key,dataset_version,province,admission_year,subject_type,score,rank_start,rank_end,same_score_count,source_id,source_url,checksum) values (:id,:businessKey,:dataset,:province,:year,:subject,:score,:rankStart,:rankEnd,:sameCount,:sourceId,:sourceUrl,:checksum)", params);
            stats.inserted++;
        } else {
            jdbc.update("update rank_segments set dataset_version=:dataset,rank_start=:rankStart,rank_end=:rankEnd,same_score_count=:sameCount,source_id=:sourceId,source_url=:sourceUrl,checksum=:checksum where business_key=:businessKey", params);
            stats.updated++;
        }
    }

    private void upsertSource(JsonNode declaration, JsonNode record, Stats stats) {
        JsonNode node = declaration != null ? declaration : record;
        String id = firstText(node, "id", "sourceId").orElse("unknown-source");
        if (declaration == null && record != null) id = text(record, "sourceId").orElse(id);
        String name = firstText(node, "name", "title", "schoolName").orElse(id);
        String publisher = text(node, "publisher").orElse("公开招生数据来源");
        String url = firstText(node, "sourceUrl", "url").orElse(record == null ? "https://gaokao.chsi.com.cn/" : sourceUrl(record));
        String quality = firstText(node, "sourceQuality", "quality").orElse(record == null ? "unknown-source" : text(record, "sourceQuality").orElse("unknown-source"));
        String checksum = Ids.sha256(node.toString());
        Integer count = jdbc.queryForObject("select count(*) from data_sources where id=:id", Map.of("id", id), Integer.class);
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("id", id).addValue("name", truncate(name, 300))
                .addValue("publisher", truncate(publisher, 200)).addValue("url", url).addValue("quality", truncate(quality, 240))
                .addValue("published", instant(node, "sourcePublishedAt", "publishedAt").orElse(null), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("retrieved", OffsetDateTime.now(ZoneOffset.UTC), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("checksum", checksum).addValue("cautions", arrayOrFields(node, "cautions", "usage", "evidenceBoundary"));
        if (count == null || count == 0) {
            jdbc.update("insert into data_sources(id,name,publisher,source_url,source_quality,source_published_at,retrieved_at,checksum,cautions_json) values (:id,:name,:publisher,:url,:quality,:published,:retrieved,:checksum,:cautions)", params);
            stats.sources++;
        } else if (declaration != null) {
            jdbc.update("update data_sources set name=:name,publisher=:publisher,source_url=:url,source_quality=:quality,source_published_at=:published,retrieved_at=:retrieved,checksum=:checksum,cautions_json=:cautions where id=:id", params);
        }
    }

    private Existing findExisting(String table, String businessKey) {
        return jdbc.query("select id,checksum from " + table + " where business_key=:key", Map.of("key", businessKey),
                rs -> rs.next() ? new Existing(rs.getString(1), rs.getString(2)) : null);
    }

    private static String businessKey(JsonNode record, String dataType) {
        return Ids.sha256(String.join("|", text(record, "province").orElse(""),
                text(record, "year").orElse(""), text(record, "subjectType").orElse(""),
                text(record, "batch").orElse(""), firstText(record, "schoolCode", "schoolName").orElse(""),
                firstText(record, "majorCode", "majorName", "majorGroup").orElse(""), dataType,
                text(record, "admissionSubtype").orElse("")));
    }

    private static String normalizedDataType(String value) {
        String normalized = value.trim().replace('-', '_').toUpperCase(Locale.ROOT);
        // Both reference projects use "rank-conversion" for one-score-one-rank rows,
        // while the new schema calls the same fact type RANK_SEGMENT.
        return normalized.equals("RANK_CONVERSION") ? "RANK_SEGMENT" : normalized;
    }

    private static String subjectList(JsonNode record, boolean required) {
        String field = required ? "requiredSubjects" : "anySubjects";
        JsonNode direct = record.get(field);
        if (direct != null && direct.isArray()) return direct.toString();
        String rule = firstText(record, "electiveRequirement", "subjectRequirement").orElse("");
        List<String> result = new ArrayList<>();
        for (String subject : List.of("物理", "化学", "生物", "历史", "政治", "地理")) {
            if (rule.contains(subject) && (required ? !rule.contains("任选") : rule.contains("任选"))) result.add(subject);
        }
        return Jsons.write(result);
    }

    private static String arrayJson(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return "[]";
        return value.isArray() ? value.toString() : Jsons.write(List.of(value.asText()));
    }

    private static String arrayOrFields(JsonNode node, String arrayField, String... fields) {
        JsonNode array = node.get(arrayField);
        if (array != null && array.isArray()) return array.toString();
        List<String> values = new ArrayList<>();
        for (String field : fields) text(node, field).ifPresent(values::add);
        return Jsons.write(values);
    }

    private static String sourceUrl(JsonNode record) {
        return firstText(record, "sourceUrl", "sourcePageUrl", "sourceMirrorUrl").orElse("https://gaokao.chsi.com.cn/");
    }

    private static Optional<String> text(JsonNode node, String field) {
        if (node == null) return Optional.empty();
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || value.asText().isBlank()) return Optional.empty();
        return Optional.of(value.asText().trim());
    }

    private static Optional<String> firstText(JsonNode node, String... fields) {
        for (String field : fields) {
            Optional<String> value = text(node, field);
            if (value.isPresent()) return value;
        }
        return Optional.empty();
    }

    private static String requiredText(JsonNode node, String field) {
        return text(node, field).orElseThrow(() -> new IllegalArgumentException(field + " missing"));
    }

    private static Optional<Integer> integer(JsonNode node, String field) {
        return text(node, field).flatMap(value -> {
            try { return Optional.of((int) Math.round(Double.parseDouble(value.replaceAll("[^0-9.-]", "")))); }
            catch (Exception ignored) { return Optional.empty(); }
        });
    }

    private static Optional<Integer> firstInteger(JsonNode node, String... fields) {
        for (String field : fields) {
            Optional<Integer> value = integer(node, field);
            if (value.isPresent()) return value;
        }
        return Optional.empty();
    }

    private static Optional<Integer> integerFromText(JsonNode node, String field) {
        return integer(node, field);
    }

    private static Optional<BigDecimal> decimal(JsonNode node, String... fields) {
        return firstText(node, fields).flatMap(value -> {
            try { return Optional.of(new BigDecimal(value.replaceAll("[^0-9.-]", ""))); }
            catch (Exception ignored) { return Optional.empty(); }
        });
    }

    private static Optional<Boolean> bool(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? Optional.empty() : Optional.of(value.asBoolean());
    }

    private static Optional<OffsetDateTime> instant(JsonNode node, String... fields) {
        Optional<String> raw = firstText(node, fields);
        if (raw.isEmpty()) return Optional.empty();
        String value = raw.get();
        try { return Optional.of(OffsetDateTime.parse(value)); } catch (Exception ignored) { }
        try { return Optional.of(Instant.parse(value).atOffset(ZoneOffset.UTC)); } catch (Exception ignored) { }
        try { return Optional.of(LocalDate.parse(value.substring(0, 10)).atStartOfDay().atOffset(ZoneOffset.UTC)); } catch (Exception ignored) { }
        return Optional.empty();
    }

    private static String truncate(String value, int length) {
        if (value == null || value.length() <= length) return value;
        return value.substring(0, length);
    }

    private record Existing(String id, String checksum) {
    }

    public record ImportOptions(String datasetVersion, boolean dryRun, List<String> provinces,
                                List<Integer> years, List<String> dataTypes) {
        public ImportOptions {
            provinces = provinces == null ? List.of() : List.copyOf(provinces);
            years = years == null ? List.of() : List.copyOf(years);
            dataTypes = dataTypes == null ? List.of() : dataTypes.stream().map(AdmissionDataImporter::normalizedDataType).toList();
        }
    }

    public record Failure(int recordIndex, String reason, String rawExcerpt) {
    }

    public record ImportResult(String datasetVersion, int sources, int readRecords, int insertedRecords,
                               int updatedRecords, int skippedRecords, int duplicateRecords,
                               List<Failure> failures) {
    }

    private static final class Stats {
        int sources;
        int read;
        int inserted;
        int updated;
        int skipped;
        int duplicates;
        final List<Failure> failures = new ArrayList<>();

        ImportResult result(String dataset) {
            return new ImportResult(dataset, sources, read, inserted, updated, skipped, duplicates, List.copyOf(failures));
        }
    }
}
