package com.wuyunbin.rag.desktop;

import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.flyway.autoconfigure.FlywayConfigurationCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

@Configuration(proxyBeanMethods = false)
@Profile("desktop")
class DesktopDatabaseMigration {
    static final String LEGACY_SCRIPTS = "db/desktop-legacy";
    static final String SHARED_SCRIPTS = "db/desktop-shared";
    private static final String NATIVE_SCRIPTS = "db/native-desktop";
    private static final String LEGACY_V8 = "V8__desktop_index_connection.sql";
    private static final String LEGACY_V9 = "V9__report_generation_snapshot.sql";
    private static final String MAIN_V8 = "V8__ocr_pdf_imports.sql";
    private static final String MAIN_V9 = "V9__ocr_index_publication.sql";
    private static final String V12 = "V12__desktop_upgrade_compatibility.sql";

    enum Lineage { MAIN, LEGACY_PENDING, LEGACY_UPGRADED }
    record Applied(String script, Integer checksum, boolean success) {}

    @Bean
    static BeanFactoryPostProcessor migrateBeforeVectorStore() {
        // An upgrade waiting for backup confirmation must not initialize a new Milvus collection.
        return factory -> {
            for (String name : factory.getBeanNamesForType(VectorStore.class, false, false)) {
                var definition = factory.getBeanDefinition(name);
                var dependencies = new LinkedHashSet<>(List.of("flywayInitializer"));
                if (definition.getDependsOn() != null) {
                    dependencies.addAll(Arrays.asList(definition.getDependsOn()));
                }
                definition.setDependsOn(dependencies.toArray(String[]::new));
            }
        };
    }

    @Bean
    FlywayConfigurationCustomizer desktopMigrationLocations(Environment environment) {
        String marker = System.getenv("ROCH_DESKTOP_UPGRADE_MARKER");
        boolean confirmed = "true".equals(System.getenv("ROCH_DESKTOP_UPGRADE_CONFIRMED"));
        boolean nativeDesktop = environment.matchesProfiles("native-desktop");
        return configuration -> configure(configuration, marker == null ? null : Path.of(marker), confirmed, nativeDesktop);
    }

    static void configure(FluentConfiguration configuration, Path marker, boolean confirmed) {
        configure(configuration, marker, confirmed, false);
    }

    static void configure(FluentConfiguration configuration, Path marker, boolean confirmed, boolean nativeDesktop) {
        try {
            var history = readHistory(configuration);
            var legacyChecksums = Map.of("8", checksum(LEGACY_V8), "9", checksum(LEGACY_V9));
            var lineage = classify(history, legacyChecksums);
            // The desktop launcher owns this database. Unexpected future versions must fail validation.
            configuration.ignoreMigrationPatterns(new String[0]).validateOnMigrate(true);
            if (nativeDesktop) {
                if (lineage != Lineage.MAIN) {
                    throw new IllegalStateException("原生 Windows 版使用独立数据库，不能连接旧版 Docker 数据库。");
                }
                configuration.locations("classpath:db/migration", "classpath:" + NATIVE_SCRIPTS)
                        .failOnMissingLocations(true);
                return;
            }
            if (lineage == Lineage.MAIN) {
                return;
            }

            configuration.locations("classpath:" + SHARED_SCRIPTS, "classpath:" + LEGACY_SCRIPTS)
                    .failOnMissingLocations(true);
            if (lineage == Lineage.LEGACY_PENDING && !confirmed) {
                if (marker != null && marker.isAbsolute()) {
                    Files.writeString(marker, "legacy-desktop");
                }
                throw new IllegalStateException("旧版 Roch 数据库需要升级。请先备份并在启动器中确认。");
            }
        } catch (IOException | SQLException failure) {
            throw new IllegalStateException("无法检查 Roch 数据库迁移历史。", failure);
        }
    }

    static Lineage classify(Map<String, Applied> history, Map<String, Integer> legacyChecksums) {
        Applied versionEight = history.get("8");
        Applied versionNine = history.get("9");
        if (versionEight == null && versionNine == null
                || isScript(versionEight, MAIN_V8) && (versionNine == null || isScript(versionNine, MAIN_V9))) {
            return Lineage.MAIN;
        }
        boolean legacyEight = isScript(versionEight, LEGACY_V8)
                && legacyChecksums.get("8").equals(versionEight.checksum());
        boolean legacyNine = isScript(versionNine, LEGACY_V9)
                && legacyChecksums.get("9").equals(versionNine.checksum());
        if (legacyEight && legacyNine && isScript(history.get("12"), V12)) {
            return Lineage.LEGACY_UPGRADED;
        }
        if (legacyEight && (legacyNine || versionNine == null && history.size() == 1)
                && !history.containsKey("12")) {
            return Lineage.LEGACY_PENDING;
        }
        throw new IllegalStateException("Roch 数据库迁移记录混杂、校验值不符或包含未知版本。请核对数据来源及备份。");
    }

    private static boolean isScript(Applied migration, String script) {
        return migration != null && migration.success() && script.equals(migration.script());
    }

    private static Map<String, Applied> readHistory(FluentConfiguration configuration) throws SQLException {
        Map<String, Applied> history = new HashMap<>();
        try (var connection = configuration.getDataSource().getConnection();
             var statement = connection.createStatement()) {
            String schema = configuration.getDefaultSchema();
            if (schema == null) {
                String[] schemas = configuration.getSchemas();
                schema = schemas.length == 0 ? connection.getSchema() : schemas[0];
            }
            String table = statement.enquoteIdentifier(schema, true) + "."
                    + statement.enquoteIdentifier(configuration.getTable(), true);
            try (var lookup = connection.prepareStatement("SELECT to_regclass(?)")) {
                lookup.setString(1, table);
                try (var result = lookup.executeQuery()) {
                    if (!result.next() || result.getString(1) == null) {
                        return history;
                    }
                }
            }
            try (var rows = statement.executeQuery("SELECT version, script, checksum, success FROM " + table
                    + " WHERE version IN ('8', '9', '10', '11', '12')")) {
                while (rows.next()) {
                    var previous = history.put(rows.getString("version"), new Applied(rows.getString("script"),
                            rows.getObject("checksum", Integer.class), rows.getBoolean("success")));
                    if (previous != null) {
                        throw new IllegalStateException("Roch 数据库包含重复的迁移版本。");
                    }
                }
            }
        }
        return history;
    }

    private static int checksum(String script) throws IOException {
        var resource = new ClassPathResource(LEGACY_SCRIPTS + "/" + script);
        var checksum = new CRC32();
        // Flyway hashes SQL lines without line separators, independent of checkout line endings.
        try (var reader = new BufferedReader(new InputStreamReader(resource.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                checksum.update(line.getBytes(StandardCharsets.UTF_8));
            }
        }
        return (int) checksum.getValue();
    }
}
