package io.restfs;

import org.springframework.boot.SpringApplication;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@EnableScheduling
@SpringBootApplication
public class RestFsApplication {

    public static void main(String[] args) {
        SpringApplication.run(RestFsApplication.class, args);
    }
}
