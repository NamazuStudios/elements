package dev.getelements.elements.deployment.jetty;

import dev.getelements.elements.config.ModuleDefaults;

import java.util.Properties;

import static dev.getelements.elements.cluster.common.Constants.*;
import static dev.getelements.elements.sdk.model.Constants.CORS_ALLOWED_ORIGINS;

public class AppServeModuleDefaults implements ModuleDefaults {

    @Override
    public Properties get() {
        final var properties = new Properties();
        properties.setProperty(HTTP_TIMEOUT_MSEC, "180000");
        properties.setProperty(SRV_QUERY, "_elements._tcp.internal");
        properties.setProperty(SRV_SERVERS, "");
        properties.setProperty(CORS_ALLOWED_ORIGINS, "*");
        return properties;
    }

}
