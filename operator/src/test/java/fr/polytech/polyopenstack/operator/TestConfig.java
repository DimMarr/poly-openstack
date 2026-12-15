package fr.polytech.polyopenstack.operator;

import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.util.Map;

/** OperatorConfig with its defaults, for plain unit tests. */
final class TestConfig {

    static final String PUBLIC_URL = "https://192.0.2.1:6443";

    private TestConfig() {
    }

    static OperatorConfig create(Map<String, String> overrides) {
        SmallRyeConfigBuilder builder = new SmallRyeConfigBuilder()
                .withMapping(OperatorConfig.class)
                .addDiscoveredConverters()
                .withDefaultValue("polyopenstack.kube.public-url", PUBLIC_URL);
        overrides.forEach(builder::withDefaultValue);
        SmallRyeConfig config = builder.build();
        return config.getConfigMapping(OperatorConfig.class);
    }
}
