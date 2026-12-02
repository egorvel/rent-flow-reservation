package com.rentflow.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.ConfigTreePropertySource;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
@Profile("kafka-secured")
public class SecuredKafkaConfigurationValidator {
    public SecuredKafkaConfigurationValidator(
            ConfigurableEnvironment environment, ProducerFactory<?, ?> producer, KafkaAdmin admin) {
        Map<String, String> required = Map.of(
                "security.protocol", "SASL_SSL",
                "sasl.mechanism", "SCRAM-SHA-512",
                "ssl.truststore.type", "PEM",
                "ssl.endpoint.identification.algorithm", "https",
                "sasl.jaas.config", credentialFile(environment),
                "ssl.truststore.location", trustFile(environment));
        for (Map<String, Object> client :
                List.of(producer.getConfigurationProperties(), admin.getConfigurationProperties())) {
            for (Map.Entry<String, String> entry : required.entrySet()) {
                if (!Objects.equals(entry.getValue(), client.get(entry.getKey()))) {
                    throw new IllegalStateException("Secured Kafka clients require the configured " + entry.getKey());
                }
            }
        }
    }

    private static String credentialFile(ConfigurableEnvironment environment) {
        String key = "spring.kafka.properties.sasl.jaas.config";
        for (PropertySource<?> source : environment.getPropertySources()) {
            if (!ConfigurationPropertySources.isAttachedConfigurationPropertySource(source)
                    && source.containsProperty(key)) {
                String value = environment.getProperty(key);
                if (source instanceof ConfigTreePropertySource && StringUtils.hasText(value)) {
                    return value;
                }
                break;
            }
        }
        throw new IllegalStateException("Secured Kafka requires SASL credentials from a config tree");
    }

    private static String trustFile(ConfigurableEnvironment environment) {
        String location = environment.getProperty("spring.kafka.properties.ssl.truststore.location");
        if (StringUtils.hasText(location)) {
            Path file = Path.of(location);
            if (Files.isRegularFile(file) && Files.isReadable(file)) {
                return location;
            }
        }
        throw new IllegalStateException("Secured Kafka requires a readable PEM trust file");
    }
}
