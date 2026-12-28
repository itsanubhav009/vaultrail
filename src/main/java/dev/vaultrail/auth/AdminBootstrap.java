package dev.vaultrail.auth;

import dev.vaultrail.common.ApiException;
import dev.vaultrail.common.ErrorCode;
import dev.vaultrail.config.VaultrailProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/** Creates the configured admin account if it is missing. An existing account is left as it is. */
@Component
class AdminBootstrap implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(AdminBootstrap.class);

    private final VaultrailProperties.Admin admin;
    private final AuthService auth;

    AdminBootstrap(VaultrailProperties properties, AuthService auth) {
        this.admin = properties.admin();
        this.auth = auth;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!admin.isConfigured()) {
            return;
        }
        try {
            auth.register(admin.email(), admin.password(), Role.ADMIN);
            log.info("created the admin account");
        } catch (ApiException e) {
            if (e.code() != ErrorCode.EMAIL_TAKEN) {
                throw e;
            }
        }
    }
}
