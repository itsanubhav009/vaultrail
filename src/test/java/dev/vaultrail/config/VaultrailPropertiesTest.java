package dev.vaultrail.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/** Uses the real application.yml, so it also proves that the file contains no usable secret. */
class VaultrailPropertiesTest {
    private final ApplicationContextRunner app = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(Config.class);

    @Configuration
    @EnableConfigurationProperties(VaultrailProperties.class)
    static class Config {}

    @Test
    void startupFailsWithoutAJwtSecret() {
        app.withPropertyValues("JWT_SECRET=")
                .run(context ->
                        assertThat(context).getFailure().rootCause().hasMessageContaining("JWT_SECRET must be set"));
    }

    @Test
    void startupFailsWithAShortJwtSecret() {
        app.withPropertyValues("JWT_SECRET=" + "x".repeat(31))
                .run(context -> assertThat(context).hasFailed());
        app.withPropertyValues("JWT_SECRET=" + "x".repeat(32))
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    void theCacheMustNotOutliveTheKeys() {
        app.withPropertyValues("JWT_SECRET=" + "x".repeat(32), "vaultrail.idempotency.cache-ttl=8d")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void secretsAreNotPrinted() {
        assertThat(new VaultrailProperties.Jwt("top-secret", null).toString()).doesNotContain("top-secret");
        assertThat(new VaultrailProperties.Admin("a@example.test", "top-secret").toString())
                .doesNotContain("top-secret");
    }
}
