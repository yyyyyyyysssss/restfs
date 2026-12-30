package io.restfs;

import org.springframework.boot.SpringApplication;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@EnableScheduling
@SpringBootApplication
public class RestFsApplication {

    public static void main(String[] args) {
        StandaloneBootstrap.Result bootstrap = StandaloneBootstrap.prepare(args);
        if (!bootstrap.shouldStart()) {
            return;
        }
        var app = new SpringApplication(RestFsApplication.class);
        if (bootstrap.summary() != null) {
            app.setDefaultProperties(java.util.Map.of(
                    "spring.main.banner-mode", "off",
                    "mybatis-plus.global-config.banner", "false",
                    "logging.threshold.console", "WARN"));
        }
        var context = app.run(bootstrap.filteredArgs());
        if (bootstrap.summary() != null) {
            bootstrap.summary().print(context.getEnvironment(), System.out);
        }
    }
}
