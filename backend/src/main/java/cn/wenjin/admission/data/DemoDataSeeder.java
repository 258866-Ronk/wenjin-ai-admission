package cn.wenjin.admission.data;

import cn.wenjin.admission.config.AppProperties;
import cn.wenjin.admission.data.AdmissionDataImporter.ImportOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.io.ResourceLoader;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class DemoDataSeeder implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(DemoDataSeeder.class);
    private final AppProperties properties;
    private final ResourceLoader resourceLoader;
    private final AdmissionDataImporter importer;
    private final JdbcClient jdbc;

    public DemoDataSeeder(AppProperties properties, ResourceLoader resourceLoader,
                          AdmissionDataImporter importer, JdbcClient jdbc) {
        this.properties = properties;
        this.resourceLoader = resourceLoader;
        this.importer = importer;
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!properties.importer().seedEnabled()) return;
        Integer count = jdbc.sql("select count(*) from admission_records").query(Integer.class).single();
        if (count == null || count == 0) {
            var result = importer.importResource(resourceLoader.getResource(properties.importer().demoPath()),
                    new ImportOptions("demo-2025-v1", false, List.of(), List.of(), List.of()));
            log.info("Demo data seeded: read={}, inserted={}, failures={}",
                    result.readRecords(), result.insertedRecords(), result.failures().size());
        }
        // 补充包始终执行幂等导入，让已有演示数据卷也能在升级后获得新增省份记录。
        var supplement = importer.importResource(resourceLoader.getResource(properties.importer().demoSupplementPath()),
                new ImportOptions("demo-2025-v2", false, List.of(), List.of(), List.of()));
        log.info("Demo supplement seeded: read={}, inserted={}, updated={}, duplicates={}, failures={}",
                supplement.readRecords(), supplement.insertedRecords(), supplement.updatedRecords(),
                supplement.duplicateRecords(), supplement.failures().size());
    }
}
