package com.tomato.live;

import com.tomato.live.auth.AdminProvisioning;
import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.enums.SecuritySchemeType;
import io.swagger.v3.oas.annotations.info.Info;
import io.swagger.v3.oas.annotations.security.SecurityScheme;
import java.util.UUID;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.ObjectMapper;

@OpenAPIDefinition(info = @Info(title = "Tomato Live API", version = "v1"))
@SecurityScheme(name = "bearerAuth", type = SecuritySchemeType.HTTP, scheme = "bearer", bearerFormat = "JWT")
@SpringBootApplication
public class TomatoLiveApplication {

    public static void main(String[] args) {
        if (args.length > 0 && args[0].equals("issue-admin")) {
            if (args.length > 2) {
                throw new IllegalArgumentException("Usage: issue-admin [existing-admin-id]");
            }
            UUID existingId = args.length == 2 ? UUID.fromString(args[1]) : null;
            try (ConfigurableApplicationContext context = new SpringApplicationBuilder(TomatoLiveApplication.class)
                    .web(WebApplicationType.NONE)
                    .run()) {
                AdminProvisioning.Credentials credentials = context.getBean(AdminProvisioning.class).issue(existingId);
                System.out.println(context.getBean(ObjectMapper.class).writeValueAsString(credentials));
            }
            return;
        }
        SpringApplication.run(TomatoLiveApplication.class, args);
    }
}
