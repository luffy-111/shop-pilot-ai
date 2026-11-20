package com.shoppilot.backend;

import com.shoppilot.backend.config.CoordinatedApplicationContextFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class BackendJavaApplication {

    public static void main(String[] args) {
        var application = new SpringApplication(BackendJavaApplication.class);
        application.setApplicationContextFactory(new CoordinatedApplicationContextFactory());
        application.addInitializers(CoordinatedApplicationContextFactory::registerShutdownCompletion);
        application.run(args);
    }

}
