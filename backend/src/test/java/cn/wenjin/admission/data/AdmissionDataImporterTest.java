package cn.wenjin.admission.data;

import cn.wenjin.admission.WenjinApplication;
import cn.wenjin.admission.data.AdmissionDataImporter.ImportOptions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(classes = WenjinApplication.class, properties = {
        "spring.datasource.url=jdbc:h2:mem:importtest;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "app.importer.seed-enabled=false"})
@Transactional
class AdmissionDataImporterTest {
    @Autowired AdmissionDataImporter importer;
    @Autowired AdmissionDataRepository repository;
    @Autowired JdbcClient jdbc;
    private final ClassPathResource sample = new ClassPathResource("demo/demo-admissions.json");
    private final ImportOptions options = new ImportOptions("demo-2025-v1", false, List.of(), List.of(), List.of());

    @Test
    void importIsIdempotentAndPreservesDataSemantics() {
        var first = importer.importResource(sample, options);
        var second = importer.importResource(sample, options);
        assertThat(first.failures()).isEmpty();
        assertThat(second.failures()).isEmpty();
        assertThat(first.insertedRecords()).isPositive();
        assertThat(second.duplicateRecords()).isEqualTo(first.insertedRecords());
        assertThat(jdbc.sql("select count(*) from rank_segments").query(Long.class).single()).isEqualTo(6);
        assertThat(jdbc.sql("select count(*) from admission_records where formal_score_scope='control-line-only'")
                .query(Long.class).single()).isPositive();
        assertThat(jdbc.sql("select count(*) from admission_records where rank_unavailable=true and min_rank_end is null")
                .query(Long.class).single()).isPositive();
    }

    @Test
    void dryRunLeavesSourcesAdmissionsAndRanksUntouched() {
        var dry = new ImportOptions("demo-2025-v1", true, List.of(), List.of(), List.of());
        var preview = importer.importResource(sample, dry);
        assertThat(preview.failures()).isEmpty();
        assertThat(preview.insertedRecords()).isPositive();
        assertThat(jdbc.sql("select count(*) from data_sources").query(Long.class).single()).isZero();
        assertThat(jdbc.sql("select count(*) from admission_records").query(Long.class).single()).isZero();
        assertThat(jdbc.sql("select count(*) from rank_segments").query(Long.class).single()).isZero();
    }

    @Test
    void aControlLineDoesNotReplaceAdmissionsOrAllowFutureData() {
        importer.importResource(sample, options);
        var result = repository.resolveCandidates("广东", 2026, "物理类", "本科批");
        assertThat(result.historicalFallback()).isTrue();
        assertThat(result.dataYear()).isEqualTo(2025);
        assertThat(result.records()).isNotEmpty().allMatch(r -> r.year() == 2025 && "广东".equals(r.province()));
        assertThat(repository.resolveCandidates("广东", 2024, "物理类", "本科批").records()).isEmpty();
        assertThat(repository.resolveCandidates("广东", 2026, "历史类", "本科批").records()).isEmpty();
    }
}
