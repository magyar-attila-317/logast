package dev.logast.export;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** #386: where a Node service's TypeORM connects, as keys its deployment fills. */
class TypeOrmDataSourcesTest {
    @TempDir
    Path tmp;

    @Test
    void theOptionsOfADataSourceNameItsServerAsKeysTheDeploymentFills() throws IOException {
        Path root = tmp.resolve("cache");
        Path src = Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("package.json"), """
                {"name": "@example/cache-service", "dependencies": {"typeorm": "0.3.20", "@nestjs/typeorm": "10.0.0"}}
                """);
        Files.writeString(src.resolve("data-source.ts"), """
                import { DataSource } from 'typeorm';

                export const AppDataSource = new DataSource({
                  type: 'postgres',
                  host: process.env.DB_HOST,
                  port: parseInt(process.env.DB_PORT ?? '5432', 10),
                  username: process.env.DB_USER,
                  password: process.env.DB_PASSWORD,
                  database: process.env.DB_NAME || 'cache',
                  entities: [__dirname + '/**/*.entity{.ts,.js}'],
                  migrations: ['dist/migrations/*.js'],
                });
                """);
        Files.writeString(src.resolve("app.module.ts"), """
                import { Module } from '@nestjs/common';
                import { ConfigService } from '@nestjs/config';
                import { TypeOrmModule } from '@nestjs/typeorm';

                @Module({
                  imports: [
                    TypeOrmModule.forRootAsync({
                      inject: [ConfigService],
                      useFactory: (config: ConfigService) => ({
                        type: 'mysql',
                        name: 'reports',
                        url: config.get<string>('REPORTS_DB_URL'),
                        autoLoadEntities: true,
                      }),
                    }),
                  ],
                })
                export class AppModule {}
                """);

        assertThat(TypeOrmDataSources.find(root)).extracting(d -> d.key() + " = " + d.url() + " @ " + d.file() + ":" + d.line())
                .containsExactly("typeorm.reports.url = ${REPORTS_DB_URL} @ src/app.module.ts:10",
                        "typeorm.datasource2.url = postgresql://${DB_HOST}:${DB_PORT:5432}/${DB_NAME:cache} @ src/data-source.ts:4");

        StringWriter out = new StringWriter();
        Export.node(root, "cache", "test", null, out, null);
        assertThat(out.toString()).contains("\"id\":\"service:cache-service\"", "\"runtime\":\"node\"",
                "\"datasourceKeys\":[\"typeorm.reports.url\",\"typeorm.datasource2.url\"]",
                "\"typeorm.datasource2.url\":{\"base\":\"postgresql://${DB_HOST}:${DB_PORT:5432}/${DB_NAME:cache}\"}");
    }
}
