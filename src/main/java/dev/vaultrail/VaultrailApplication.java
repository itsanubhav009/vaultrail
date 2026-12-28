package dev.vaultrail;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class VaultrailApplication {
    public static void main(String[] args) {
        SpringApplication.run(VaultrailApplication.class, args);
    }
}
